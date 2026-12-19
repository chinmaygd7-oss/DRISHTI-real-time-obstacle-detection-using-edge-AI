# DRISHTI-real-time-obstacle-detection-using-edge-AI

An intelligent smartphone-based navigation assistant designed for visually impaired individuals.

About the Project

Drishti is an AI-powered Android application designed to help visually impaired individuals understand their surroundings and navigate more independently. It uses smartphone camera input, artificial intelligence, voice interaction, and audio feedback to provide real-time environmental awareness.

The application aims to identify surrounding objects and potential obstacles, process relevant detections, and communicate useful information through voice-based alerts.

Key Features

- Real-Time Object Detection: Identifies objects and potential obstacles using the smartphone camera.
- Indoor Assistance: Provides environmental awareness and obstacle-recognition support.
- Outdoor Navigation: Designed to support destination-based pedestrian navigation and turn-by-turn guidance.
- Voice Interaction: Allows users to interact with application features through voice commands.
- Audio Feedback: Provides spoken notifications about relevant objects and surroundings.
- Distance Awareness: Designed to communicate obstacle distances when reliable distance estimation is available.
- Accessibility-Focused Interface: Prioritises voice interaction and accessible controls.
- On-Device AI: Aims to perform core AI processing locally on the smartphone.

AI and Machine Learning

Drishti uses object-detection models trained using two Kaggle datasets:

1. ROD – Real-Time Object/Obstacle Detection Dataset
   
   - Provides obstacle-related image samples.
   - Supports training for environmental object recognition.

2. 26-Class Object Detection Dataset
   
   - Provides a broader range of object categories.
   - Helps extend the model's object-recognition capabilities.

The models are trained with the assistance of Antigravity. Their performance is evaluated using standard object-detection metrics such as:

- Precision
- Recall
- Mean Average Precision (mAP)
- Inference Time

Note: Actual model performance, class mappings, and supported categories depend on the final training and evaluation results.

Technology Stack

Component| Technology
Platform| Android
Programming Language| Kotlin
UI Framework| Jetpack Compose
Camera Integration| CameraX
AI / ML| Object Detection
Dataset Sources| Kaggle
Development Assistance| Antigravity
Voice Output| Android Text-to-Speech
Voice Input| Android Speech Recognition / On-device ASR
Navigation Data| OpenStreetMap (planned)
Version Control| Git and GitHub

The project prioritises free and open-source technologies wherever possible.

System Workflow

1. The smartphone camera captures the surrounding environment.
2. The trained AI model processes the captured image.
3. The model identifies objects and potential obstacles.
4. The detection-processing component filters and prioritises relevant information.
5. The application generates appropriate audio notifications.
6. Users receive environmental awareness and navigation assistance through voice interaction.

Project Structure

The Android application follows a modular architecture to separate responsibilities such as:

- Application and user interface
- Camera and image processing
- AI model inference
- Object and obstacle detection
- Voice input and output
- Indoor positioning and navigation
- Outdoor routing and guidance
- Settings and data management

Refer to the source repository for the actual module and package structure.

Installation and Setup

1. Clone the repository:
   
   git clone <YOUR_GITHUB_REPOSITORY_URL>

2. Open the project in Android Studio.

3. Allow Gradle to sync the project and download the required dependencies.

4. Connect a compatible Android device or configure an emulator.

5. Build and run the application.

6. Grant the necessary permissions when prompted, such as camera, microphone, and location access, depending on the features being tested.

Hardware Requirements

- Android smartphone with a camera.
- Microphone and speaker or compatible Bluetooth audio device.
- Location services for outdoor navigation.
- Internet connectivity for features that require online map data or services.

Development Status

Drishti is under active development.

Component| Status
Android application| Under development
Object-detection model training| Initial training completed
Indoor obstacle recognition| Under development
Voice interaction| Under development
Audio feedback| Under development
Indoor navigation| Under development
Outdoor pedestrian navigation| Under development
On-device optimisation| Planned and being evaluated

Future Enhancements

- Improve object-detection accuracy using additional datasets.
- Introduce terrain and ground-level hazard segmentation.
- Improve distance estimation and spatial awareness.
- Implement reliable offline voice recognition.
- Enhance pedestrian routing and turn-by-turn guidance.
- Optimise model performance, battery consumption, and inference speed.
- Conduct structured usability and accessibility testing.

Open-Source and Dataset Considerations

Drishti aims to use free and open-source development tools and publicly available datasets. Individual dataset licences and third-party software licences must be checked and respected before redistribution or publication.

Disclaimer

Drishti is an assistive technology prototype intended to support environmental awareness and navigation. It is not a replacement for a mobility cane, guide dog, trained mobility assistance, or personal judgement. Detection and navigation outputs may be inaccurate, delayed, or unavailable. Users should follow established mobility and road-safety practices.

Project Vision

Making everyday navigation more accessible through intelligent, voice-first technology.
