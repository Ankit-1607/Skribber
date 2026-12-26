print("Detecting Gestures")

import os
import pickle

import cv2
import mediapipe as mp
import numpy as np

CONFIDENCE_THRESHOLD = 0.7

# Continuous gestures:
#   emitted every frame while detected.
#
# Discrete gestures:
#   emitted once until the hand leaves the gesture.
CONTINUOUS_GESTURES = {
    "scroll up",
    "scroll down",
    "zoom in",
    "zoom out"
}

DISCRETE_GESTURES = {
    "next note",
    "prev note"
}

class ConfidenceThresholdFilter:
    def __init__(self, min_confidence=CONFIDENCE_THRESHOLD):
        self.min_confidence = min_confidence

    def should_accept(self, confidence):
        if confidence is None:
            return False
        return float(confidence) >= self.min_confidence


class DiscreteGestureFilter:

    def __init__(self):
        self.active_gesture = None

    def process(self, gesture):

        if self.active_gesture != gesture:
            self.active_gesture = gesture
            return True

        return False

    def reset(self):
        self.active_gesture = None

class GesturePolicy:

    def __init__(self):
        self.discrete = DiscreteGestureFilter()
        self.confidence = ConfidenceThresholdFilter(
            CONFIDENCE_THRESHOLD
        )

    def reset(self):
        self.discrete.reset()

    def process(self, gesture, confidence):

        if not self.confidence.should_accept(confidence):
            self.reset()
            return None

        gesture = gesture.strip().lower()

        if gesture in CONTINUOUS_GESTURES:
            return gesture

        if gesture in DISCRETE_GESTURES:
            if self.discrete.process(gesture):
                return gesture

        return None



def main():
    script_dir = os.path.dirname(os.path.abspath(__file__))
    model_path = os.path.join(script_dir, "model.p")

    with open(model_path, "rb") as model_file:
        model_dict = pickle.load(model_file)

    model = model_dict["model"]

    capture_img = cv2.VideoCapture(0)
    capture_img.set(cv2.CAP_PROP_BUFFERSIZE, 1)
    capture_img.set(cv2.CAP_PROP_FRAME_WIDTH, 640)
    capture_img.set(cv2.CAP_PROP_FRAME_HEIGHT, 480)

    mp_hands = mp.solutions.hands
    mp_drawing = mp.solutions.drawing_utils
    mp_drawing_styles = mp.solutions.drawing_styles

    hands = mp_hands.Hands(
        static_image_mode=False,
        max_num_hands=1,
        model_complexity=0,
        min_detection_confidence=0.6,
        min_tracking_confidence=0.5,
    )

    gesture_policy = GesturePolicy()

    while True:
        data_aux = []
        x_values = []
        y_values = []

        for _ in range(3):
            capture_img.grab()

        ret, frame = capture_img.retrieve()
        if not ret:
            print("Failed to capture image", flush=True)
            continue

        height, width, _ = frame.shape
        frame_rgb = cv2.cvtColor(frame, cv2.COLOR_BGR2RGB)

        results = hands.process(frame_rgb)
        if results.multi_hand_landmarks:
            for hand_landmarks in results.multi_hand_landmarks:
                mp_drawing.draw_landmarks(
                    frame,
                    hand_landmarks,
                    mp_hands.HAND_CONNECTIONS,
                    mp_drawing_styles.get_default_hand_landmarks_style(),
                    mp_drawing_styles.get_default_hand_connections_style(),
                )

            for hand_landmarks in results.multi_hand_landmarks:
                for landmark in hand_landmarks.landmark:
                    x_values.append(landmark.x)
                    y_values.append(landmark.y)
                    data_aux.append(landmark.x)
                    data_aux.append(landmark.y)

            if len(data_aux) == 42:
                feature_vector = np.asarray(data_aux, dtype=np.float32)
                sample = [feature_vector]

                prediction = model.predict(sample)[0]
                probabilities = model.predict_proba(sample)[0]
                confidence = float(np.max(probabilities))

                emitted_gesture = gesture_policy.process(
                    str(prediction),
                    confidence
                )

                if emitted_gesture is not None:
                    print(emitted_gesture, flush=True)

                x1 = int(min(x_values) * width)
                y1 = int(min(y_values) * height)
                x2 = int(max(x_values) * width)
                y2 = int(max(y_values) * height)

                cv2.rectangle(frame, (x1, y1), (x2, y2), (0, 0, 0), 4)
                cv2.putText(
                    frame,
                    f"{prediction} ({confidence:.2f})",
                    (x1, y1),
                    cv2.FONT_HERSHEY_SIMPLEX,
                    1.0,
                    (0, 255, 0),
                    2,
                    cv2.LINE_AA,
                )
            else:
                print(f"{len(data_aux)} features", flush=True)
        else:
            gesture_policy.reset()


        cv2.imshow("frame", frame)
        if cv2.waitKey(1) == ord("q"):
            break

    capture_img.release()
    cv2.destroyAllWindows()


if __name__ == "__main__":
    main()