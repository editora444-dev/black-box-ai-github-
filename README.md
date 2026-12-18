# Black Box using AI

Smartphone accident detection. Accelerometer + GPS feed a small neural network that decides whether an impact is a crash. If so, an SMS with time, impact strength, AI confidence and a map link is sent to an emergency contact, and the event is stored in an incident log.

- app/      Android app (Kotlin)
- ml/       train_model.py and training_report.txt
- docs/     browser demo (GitHub Pages)
- .github/  workflow that builds the APK in the cloud

Get the APK: Actions tab > latest "Build APK" run > Artifacts > BlackBoxAI-debug-apk.

The model is trained on simulated data. Retrain with real recordings for better accuracy.
