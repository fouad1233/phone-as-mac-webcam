"""Show the phone camera in Python through OBS Virtual Camera (PhoneCam feeds it).

    pip install opencv-python
    python3 examples/opencv_preview.py          # camera index 2 by default
    python3 examples/opencv_preview.py 1        # another index

List indexes with: ffmpeg -f avfoundation -list_devices true -i ""
The first run asks for camera permission for your Terminal. Press q to quit.
"""
import sys, time
import cv2

index = int(sys.argv[1]) if len(sys.argv) > 1 else 2
cap = cv2.VideoCapture(index, cv2.CAP_AVFOUNDATION)
cap.set(cv2.CAP_PROP_FRAME_WIDTH, 1920)   # OBS Virtual Camera serves 1920x1080
cap.set(cv2.CAP_PROP_FRAME_HEIGHT, 1080)
if not cap.isOpened():
    sys.exit(f"Can't open camera {index}. Check the index and the Terminal's camera permission.")

frames, t0 = 0, time.time()
while True:
    ok, frame = cap.read()
    if not ok:
        continue
    frames += 1
    if time.time() - t0 >= 2:
        print(f"{frame.shape[1]}x{frame.shape[0]}  {frames / (time.time() - t0):.0f} fps")
        frames, t0 = 0, time.time()
    cv2.imshow("PhoneCam", frame)
    if cv2.waitKey(1) & 0xFF == ord("q"):
        break
cap.release()
cv2.destroyAllWindows()
