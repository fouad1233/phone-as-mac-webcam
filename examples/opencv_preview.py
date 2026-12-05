"""Show the phone camera in Python through the virtual camera PhoneCam feeds.

    pip install opencv-python
    python3 examples/opencv_preview.py

Keep PhoneCam open on the Mac. The first run asks for camera permission for Terminal. Press q to quit.
"""
import json, subprocess, sys, time
import cv2


def find_camera(names=("PhoneCam", "OBS Virtual Camera")):
    """OpenCV numbers cameras by their unique ID, not by the system's order, so look the index up by name."""
    info = json.loads(subprocess.run(["system_profiler", "SPCameraDataType", "-json"],
                                     capture_output=True, text=True).stdout)["SPCameraDataType"]
    cams = sorted(info, key=lambda c: c["spcamera_unique-id"])  # the order OpenCV uses
    for name in names:
        for i, c in enumerate(cams):
            if c["_name"] == name:
                return i, name
    sys.exit("No PhoneCam or OBS Virtual Camera found. Cameras: " + ", ".join(c["_name"] for c in cams))


index, name = find_camera()
print(f"Using {name} (index {index})")
cap = cv2.VideoCapture(index, cv2.CAP_AVFOUNDATION)
if not cap.isOpened():
    sys.exit("Can't open the camera. Allow camera access for Terminal in System Settings → Privacy & Security → Camera.")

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
