import cv2
from pathlib import Path

video_folder = Path("videos4")
output_folder = Path("images4")
output_folder.mkdir(exist_ok=True)

seconds_between_frames = 5

image_count = 1

for video_file in video_folder.glob("*.MP4"):
    print(f"Processing {video_file.name}")

    cap = cv2.VideoCapture(str(video_file))

    fps = cap.get(cv2.CAP_PROP_FPS)
    frame_interval = int(fps * seconds_between_frames)

    frame_num = 0

    while True:
        success, frame = cap.read()

        if not success:
            break

        if frame_num % frame_interval == 0:
            output_path = output_folder / f"batch4_frame_{image_count:04d}.jpg"
            cv2.imwrite(str(output_path), frame)
            image_count += 1

        frame_num += 1

    cap.release()

print(f"Done! Extracted {image_count - 1} images.")