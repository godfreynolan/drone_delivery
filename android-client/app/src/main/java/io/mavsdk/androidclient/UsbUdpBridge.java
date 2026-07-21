package io.mavsdk.androidclient;

import android.util.Log;
import com.hoho.android.usbserial.driver.UsbSerialPort;
import com.hoho.android.usbserial.util.SerialInputOutputManager;
import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.util.Arrays;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Pumps bytes both ways between an open USB serial {@link UsbSerialPort} and a local UDP
 * endpoint, so the on-device {@code mavsdk_server} can speak MAVLink over UDP instead of
 * being handed the raw serial file descriptor (which the stock native server refused —
 * neither {@code serial://fd:} nor {@code serial:///proc/self/fd/N} started it).
 *
 * <h2>Topology</h2>
 * <pre>
 *   USB radio  &lt;--serial--&gt;  UsbUdpBridge  &lt;--UDP--&gt;  mavsdk_server (udp://:PORT, listening)
 * </pre>
 * The bridge is the UDP <em>client</em>: it owns an ephemeral local socket and always sends
 * to the fixed target {@code 127.0.0.1:PORT} where {@code mavsdk_server} listens. That keeps
 * the send path free of any "learn the peer address first" race — the target is constant.
 *
 * <h2>Threads</h2>
 * <ul>
 *   <li>USB reads run on the {@link SerialInputOutputManager}'s own worker thread; each
 *       {@link #onNewData(byte[])} chunk is forwarded to UDP from that thread.</li>
 *   <li>UDP reads run on a dedicated {@code udp->usb} thread that blocks in
 *       {@link DatagramSocket#receive}, then hands the bytes back to the USB side via
 *       {@link SerialInputOutputManager#writeAsync(byte[])} so all USB I/O stays on the one
 *       IO-manager thread.</li>
 * </ul>
 * None of this touches the UI thread.
 *
 * <p>Every hop is logged under {@link #TAG} with running byte totals so a one-way failure is
 * obvious: if {@code USB->} climbs but {@code ->UDP} never does the socket send is failing;
 * if {@code UDP<-} never climbs the server is not replying; and so on.
 */
final class UsbUdpBridge implements SerialInputOutputManager.Listener {
  static final String TAG = "UsbUdpBridge";

  private static final String LOOPBACK = "127.0.0.1";
  /** Bounded read buffer for UDP datagrams; MAVLink frames are well under 300 bytes. */
  private static final int UDP_RECV_BUFFER = 2048;
  /** Read timeout for the USB IO manager, so {@link #stop()} can unblock it promptly. */
  private static final int USB_READ_TIMEOUT_MS = 200;
  /** How often the running totals heartbeat is logged. */
  private static final int STATS_INTERVAL_SECONDS = 5;

  private final UsbSerialPort serialPort;
  private final int targetPort;

  private SerialInputOutputManager usbIoManager;
  private DatagramSocket socket;
  private InetAddress targetAddress;
  private Thread udpReceiveThread;
  private ScheduledExecutorService statsExecutor;
  private volatile boolean running;

  // Cumulative byte counters, one per hop, for the "which direction broke?" logging.
  private long usbReadTotal;
  private long udpSentTotal;
  private long udpReceivedTotal;
  private long usbWriteTotal;
  private boolean firstUsbToUdpLogged;
  private boolean firstUdpToUsbLogged;

  // Passive MAVLink framing scanner over the exact bytes we forward to UDP (== what MAVSDK
  // receives). It tells us which message IDs actually arrive over USB — e.g. whether
  // GLOBAL_POSITION_INT (33) is present at all — and whether frames span USB reads.
  private final MavlinkScanner scanner = new MavlinkScanner();

  /**
   * @param serialPort an already-open, already-configured USB serial port
   * @param targetPort the local UDP port {@code mavsdk_server} listens on (e.g. 14550)
   */
  UsbUdpBridge(UsbSerialPort serialPort, int targetPort) {
    this.serialPort = serialPort;
    this.targetPort = targetPort;
    Log.i(TAG, "Bridge CONSTRUCTED (targetPort=" + targetPort + ", serialPort=" + serialPort + ")");
  }

  /**
   * Opens the UDP socket and starts both pump directions.
   *
   * @throws IOException if the UDP socket cannot be created
   */
  void start() throws IOException {
    targetAddress = InetAddress.getByName(LOOPBACK);
    socket = new DatagramSocket(); // ephemeral local port; we are the UDP client
    running = true;
    Log.i(TAG, String.format(Locale.US,
        "Bridge starting: USB serial <-> UDP. Local udp port=%d, forwarding to %s:%d",
        socket.getLocalPort(), LOOPBACK, targetPort));

    // USB -> (onNewData) -> UDP. The IO manager spawns and owns its worker thread.
    usbIoManager = new SerialInputOutputManager(serialPort, this);
    usbIoManager.setReadTimeout(USB_READ_TIMEOUT_MS);
    usbIoManager.start();
    Log.i(TAG, "USB read loop (SerialInputOutputManager) STARTED");

    // UDP -> USB, on its own blocking-receive thread.
    udpReceiveThread = new Thread(this::udpReceiveLoop, "udp->usb");
    udpReceiveThread.start();
    Log.i(TAG, "UDP->USB receive thread STARTED");

    // Periodic totals heartbeat, so throughput in each direction is visible at a glance.
    statsExecutor = Executors.newSingleThreadScheduledExecutor(
        runnable -> new Thread(runnable, "bridge-stats"));
    statsExecutor.scheduleWithFixedDelay(this::logStats,
        STATS_INTERVAL_SECONDS, STATS_INTERVAL_SECONDS, TimeUnit.SECONDS);
    Log.i(TAG, "Periodic stats logger SCHEDULED (every " + STATS_INTERVAL_SECONDS
        + "s) — this line proves the bridge is fully running even with zero traffic");
  }

  private void logStats() {
    Log.i(TAG, String.format(Locale.US,
        "STATS (cumulative, every %ds): USB read=%d, UDP sent=%d, UDP received=%d, USB write=%d bytes",
        STATS_INTERVAL_SECONDS, usbReadTotal, udpSentTotal, udpReceivedTotal, usbWriteTotal));
    Log.i(TAG, "MAVLINK on USB (what MAVSDK receives): " + scanner.summary());
  }

  /** Stops both directions and releases the socket. Safe to call more than once. */
  void stop() {
    running = false;
    if (statsExecutor != null) {
      statsExecutor.shutdownNow();
      statsExecutor = null;
    }
    if (usbIoManager != null) {
      usbIoManager.stop();
      usbIoManager = null;
    }
    if (socket != null) {
      socket.close(); // unblocks receive()
    }
    if (udpReceiveThread != null) {
      udpReceiveThread.interrupt();
      udpReceiveThread = null;
    }
    Log.i(TAG, String.format(Locale.US,
        "Bridge stopped. Totals: USB read=%d, UDP sent=%d, UDP received=%d, USB write=%d bytes",
        usbReadTotal, udpSentTotal, udpReceivedTotal, usbWriteTotal));
  }

  // ---- USB -> UDP (runs on the SerialInputOutputManager worker thread) ----

  @Override
  public void onNewData(byte[] data) {
    if (data == null || data.length == 0) {
      return;
    }
    usbReadTotal += data.length;
    Log.d(TAG, String.format(Locale.US,
        "USB-> read %d bytes from USB (total %d)", data.length, usbReadTotal));

    // Identify the MAVLink messages in exactly these bytes (ground truth for what MAVSDK
    // will parse). Purely observational — does not alter the bytes we forward.
    scanner.onBytes(data, data.length);

    DatagramSocket currentSocket = socket;
    if (currentSocket == null || currentSocket.isClosed()) {
      return;
    }
    try {
      DatagramPacket packet =
          new DatagramPacket(data, data.length, targetAddress, targetPort);
      currentSocket.send(packet);
      udpSentTotal += data.length;
      if (!firstUsbToUdpLogged) {
        firstUsbToUdpLogged = true;
        Log.i(TAG, "First USB->UDP forward succeeded — outbound path is alive");
      }
      Log.d(TAG, String.format(Locale.US,
          "->UDP forwarded %d bytes to %s:%d (total %d)",
          data.length, LOOPBACK, targetPort, udpSentTotal));
    } catch (IOException error) {
      Log.e(TAG, "USB->UDP forward FAILED (socket send)", error);
    }
  }

  @Override
  public void onRunError(Exception error) {
    if (running) {
      Log.e(TAG, "USB IO manager error (USB read/write loop)", error);
    }
  }

  // ---- UDP -> USB (runs on the dedicated udp->usb thread) ----

  private void udpReceiveLoop() {
    byte[] buffer = new byte[UDP_RECV_BUFFER];
    while (running) {
      DatagramPacket packet = new DatagramPacket(buffer, buffer.length);
      try {
        socket.receive(packet);
      } catch (IOException error) {
        if (running) {
          Log.e(TAG, "UDP<-USB receive FAILED", error);
        }
        break; // socket closed or fatal error; stop() logs the totals
      }

      int length = packet.getLength();
      if (length == 0) {
        continue;
      }
      udpReceivedTotal += length;
      if (!firstUdpToUsbLogged) {
        firstUdpToUsbLogged = true;
        Log.i(TAG, "First UDP<-USB datagram received — inbound path is alive");
      }
      Log.d(TAG, String.format(Locale.US,
          "UDP<- received %d bytes from UDP (total %d)", length, udpReceivedTotal));

      SerialInputOutputManager manager = usbIoManager;
      if (manager == null) {
        continue;
      }
      byte[] out = Arrays.copyOf(packet.getData(), length);
      manager.writeAsync(out); // queued onto the single USB IO thread
      usbWriteTotal += length;
      Log.d(TAG, String.format(Locale.US,
          "->USB wrote %d bytes back to USB (total %d)", length, usbWriteTotal));
    }
  }

  /**
   * Incremental MAVLink v1/v2 framing scanner. It is fed the exact byte chunks delivered by
   * USB (before they go out as UDP), maintains a small carry-over buffer so it handles frames
   * that span reads, and counts how many frames of each message ID pass by. It does NOT check
   * CRC (identification only) but stays in sync via length-based framing, resyncing on the
   * next start byte if it ever loses alignment.
   *
   * <p>All access is from the single USB IO thread except {@link #summary()} which the stats
   * thread calls, so both are {@code synchronized}.
   */
  private static final class MavlinkScanner {
    private static final int STX_V1 = 0xFE; // MAVLink 1
    private static final int STX_V2 = 0xFD; // MAVLink 2
    private static final int MAX_BUFFER = 4096;

    private final byte[] buf = new byte[MAX_BUFFER];
    private int len; // valid bytes currently in buf (an in-progress/partial frame tail)

    private final TreeMap<Integer, Long> msgCounts = new TreeMap<>();
    private long frames;
    private long resyncDroppedBytes;
    private long readsWithCarryIn;   // onBytes() calls that began with a partial frame buffered
    private long readsLeavingPartial; // onBytes() calls that ended with a partial frame buffered

    synchronized void onBytes(byte[] data, int n) {
      if (len > 0) {
        readsWithCarryIn++;
      }
      if (len + n > buf.length) {
        // A real MAVLink frame is <= 280 bytes; if we somehow buffered this much we are
        // desynced. Drop what we have and resync from the fresh bytes.
        resyncDroppedBytes += len;
        len = 0;
      }
      int copy = Math.min(n, buf.length - len);
      System.arraycopy(data, 0, buf, len, copy);
      len += copy;

      int consumed = parse();
      if (consumed > 0 && consumed < len) {
        System.arraycopy(buf, consumed, buf, 0, len - consumed);
        len -= consumed;
      } else if (consumed >= len) {
        len = 0;
      }
      if (len > 0) {
        readsLeavingPartial++;
      }
    }

    /** Parses as many complete frames as possible; returns the number of bytes consumed. */
    private int parse() {
      int i = 0;
      while (true) {
        // Resync to the next start byte.
        while (i < len && (buf[i] & 0xFF) != STX_V1 && (buf[i] & 0xFF) != STX_V2) {
          i++;
          resyncDroppedBytes++;
        }
        if (i >= len) {
          return i;
        }
        int stx = buf[i] & 0xFF;
        if (i + 1 >= len) {
          return i; // need the length byte
        }
        int payloadLen = buf[i + 1] & 0xFF;
        int total;
        int msgId;
        if (stx == STX_V1) {
          total = payloadLen + 8; // STX+LEN+SEQ+SYS+COMP+MSGID(1) + payload + CRC(2)
          if (i + total > len) {
            return i; // wait for the rest of the frame
          }
          msgId = buf[i + 5] & 0xFF;
        } else {
          if (i + 2 >= len) {
            return i; // need incompat flags to know if signed
          }
          boolean signed = (buf[i + 2] & 0x01) != 0;
          total = payloadLen + 12 + (signed ? 13 : 0); // 10-byte header + payload + CRC(2) [+sig]
          if (i + total > len) {
            return i;
          }
          msgId = (buf[i + 7] & 0xFF) | ((buf[i + 8] & 0xFF) << 8) | ((buf[i + 9] & 0xFF) << 16);
        }
        msgCounts.merge(msgId, 1L, Long::sum);
        frames++;
        i += total;
      }
    }

    synchronized String summary() {
      if (frames == 0) {
        return "no complete MAVLink frames parsed yet (bytesDroppedResync=" + resyncDroppedBytes
            + ", partialBuffered=" + len + ")";
      }
      StringBuilder sb = new StringBuilder();
      sb.append("frames=").append(frames)
          .append(", spanReads(carryIn=").append(readsWithCarryIn)
          .append("/leftPartial=").append(readsLeavingPartial).append(")")
          .append(", resyncDropped=").append(resyncDroppedBytes).append(" | ids: ");
      boolean sawPosition = false;
      for (Map.Entry<Integer, Long> e : msgCounts.entrySet()) {
        int id = e.getKey();
        if (id == 33) {
          sawPosition = true;
        }
        sb.append(id).append(nameOf(id)).append("=").append(e.getValue()).append(" ");
      }
      sb.append(sawPosition
          ? "|| GLOBAL_POSITION_INT(33) IS arriving over USB"
          : "|| GLOBAL_POSITION_INT(33) NOT seen over USB yet");
      return sb.toString();
    }

    /** Short labels for the handful of IDs we care about; "" for everything else. */
    private static String nameOf(int id) {
      switch (id) {
        case 0: return "(HEARTBEAT)";
        case 1: return "(SYS_STATUS)";
        case 24: return "(GPS_RAW_INT)";
        case 30: return "(ATTITUDE)";
        case 32: return "(LOCAL_POSITION_NED)";
        case 33: return "(GLOBAL_POSITION_INT)";
        case 74: return "(VFR_HUD)";
        case 77: return "(COMMAND_ACK)";
        case 245: return "(EXTENDED_SYS_STATE)";
        case 253: return "(STATUSTEXT)";
        default: return "";
      }
    }
  }
}