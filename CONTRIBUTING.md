# Contributing to Cursorly

Thank you for your interest in improving Cursorly!

## Development Setup

1. Clone your fork of the repository:
   ```bash
   git clone https://github.com/mhsatgit/Cursorly.git
   cd Cursorly
   ```

2. Create and activate a Python virtual environment:
   ```powershell
   py -3 -m venv .venv
   .\.venv\Scripts\activate
   ```

3. Install development dependencies:
   ```powershell
   pip install -r requirements-dev.txt
   ```

4. Configure Android Studio (Optional, for Android development):

   Install **Android Studio**, open the `android/` directory, and configure the required SDK tools via **SDK Manager** (refer to README [Run Android Unit Tests & Build Debug APK](README.md#run-android-unit-tests--build-debug-apk)).

## Running Tests

Run the full automated Python test suite before opening a pull request:
```powershell
python -m unittest discover tests -v
```

If modifying Android code under `android/`, also run the Android unit tests in Android Studio (or `.\gradlew.bat testDebugUnitTest` inside `android/`). Ensure all tests pass and that any new features include corresponding test cases.

## Submitting Pull Requests

1. Create a feature branch (`git checkout -b feature/my-new-feature`).
2. Keep commits descriptive and focused.
3. Test touch and cursor responsiveness on a physical Windows device if modifying input injection or filtering code.
4. Open a pull request against the `main` branch.

## Preparing a GitHub release

1. Set the release version in `pyproject.toml`, `cursorly/__init__.py`, and `android/app/build.gradle.kts`. Increment Android's `versionCode` for every published APK update.
2. Build the x64 setup and run its smoke test as described in the [Windows build instructions](README.md#build-the-windows-installer). Use `Cursorly-Setup-x64.exe` from `dist/windows`.
3. From `android/`, run `./gradlew testDebugUnitTest lintRelease assembleRelease` (or `gradlew.bat` on Windows). The unsigned APK is written to `app/build/outputs/apk/release/app-release-unsigned.apk`.
4. Check alignment with Android SDK Build Tools `zipalign -c -P 16 4 <apk>`. If the check fails, use `zipalign -P 16 4 <apk> <aligned-apk>` to create an aligned copy before signing. Use `apksigner sign --ks <keystore> --ks-key-alias <alias> --out Cursorly-Android.apk <aligned-apk>`, then run `apksigner verify --verbose --print-certs Cursorly-Android.apk`. Use the published APK's signing certificate so existing installations can upgrade. Keep the signing key and credentials outside the repository.
5. Generate `SHA256SUMS.txt` for the final installer and signed APK. Create a draft GitHub Release for the version tag, attach both binaries and the checksum file, and check the downloads before publishing.
