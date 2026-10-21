# BharatChat Android app

Your website (bharatchatind.netlify.app) inside a real Android app, plus native code for:
- notifications that arrive even when the app is closed
- a full-screen incoming call screen with ringtone, Answer and Decline (works over the lock screen)
- "Missed call" notification when the caller hangs up

How it is built: GitHub Actions builds the APK for free (file `.github/workflows/build-apk.yml`).
Needed once: `android/app/google-services.json` from Firebase.

Folders
- `android/`  the Android project (Java code is in android/app/src/main/java/com/bharatchat/app)
- `www/`  tiny offline page (the app really loads your Netlify site)
- `website-and-server-files/`  the NEW `mainapp.html` (upload to Netlify) and `worker.js` (paste into Cloudflare)
- `WORKFLOW-build-apk.yml.txt`  copy of the build recipe, in case the `.github` folder does not upload
