BUILD (once, creates wrapper; needs Gradle 8.7+ on PATH):
  gradle wrapper --gradle-version 8.7
BUILD APK:
  ./gradlew assembleDebug
INSTALL:
  adb install -r app/build/outputs/apk/debug/app-debug.apk
OUTPUT FILES: phone Downloads/VoiceGate/*.wav + *.json (chapter markers)
TUNE: app/src/main/java/com/voicegate/RecorderService.kt -> object Cfg
