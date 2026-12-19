# TubeGrab

Ad-free Android app to search YouTube inside the app and download a video (MP4) or the audio (MP3/M4A).
Built with Kotlin + Jetpack Compose on top of [yt-dlp](https://github.com/yt-dlp/yt-dlp) (via youtubedl-android) and ffmpeg.

## What it does
- **YouTube search:** suggestions appear as you type, results show thumbnails, duration, channel and views, and a pasted video or playlist link works too
- **Other sites tab:** searches **Internet Archive** (public-domain movies, classic films, documentaries) and **Dailymotion** at the same time
- **Share to TubeGrab:** in the YouTube app tap Share → TubeGrab to open that video here
- **Download formats:**
  - MP3 audio
  - **MP3 – split into songs:** cuts album or jukebox videos at their chapters into one MP3 per song, in `Music/TubeGrab/<video name>/`. You can play or delete each song from the Downloads tab.
  - M4A audio (fast, no re-encode)
  - MP4 video at 360p / 720p / 1080p
- **Watch inside the app, no ads:** tap a thumbnail or **▶ Play** to stream right away, no download needed
  - Pick the quality: Audio only / 360p / 720p / 1080p. It remembers your choice.
  - **Background play:** keeps playing with the screen off or in another app, with controls in the notification, on the lock screen and on headphones
  - **Picture-in-picture:** press Home during a video and it shrinks to a floating window
  - **Resume:** long videos pick up where you stopped
  - Works for YouTube, Internet Archive and Dailymotion results
- **Up next + Autoplay:** the player lists similar videos (YouTube's own Mix for that video). When a video ends, the next one starts after a 5-second countdown (Cancel / Play now), like YouTube. Turn it off with the Autoplay switch. ⏮ / ⏭ work in the player, notification, lock screen and on headphones
- **Play on TV:** ▶ Play → **📺 Play on TV**, or **📺 TV** in the player, sends the video to a Chromecast, Google TV or any TV with Chromecast built-in on the same Wi-Fi. The TV streams it directly, ad-free. Quality is up to 1080p when YouTube offers a single combined stream, otherwise 360p.
- **Play on Echo Dot:** tap **▶ Echo** on any result to stream its audio on an Amazon Echo via the Tube Grab Alexa skill. You set the skill up once; see [`alexa-skill/README.md`](alexa-skill/README.md).
- **Progress:** live progress and cancel, with up to 2 downloads at once
- **Saved to:** `Music/TubeGrab` (audio) and `Movies/TubeGrab` (video), so files show up in your music player and gallery
- **App updates like the Play Store:** on launch the app checks this repo's latest release and shows an **Update available** bar, then **Update → Install**. You can also tap **Check app update** in the Downloads tab.
- **Engine updates:** yt-dlp updates itself on every launch, and the Downloads tab has an **Update engine** button
- Works on Android 7.0 and newer

## Version history
- **1.0:** YouTube search plus MP3/MP4 downloads
- **1.1:** Other sites tab (Internet Archive + Dailymotion), fixed signing key so updates install over the old version (see Signing key)
- **1.2:** In-app updater, plus MP3 split into songs with per-song play and delete
- **1.3:** ▶ Echo: play on Echo Dot or add to its queue, through the Tube Grab Alexa skill
- **1.4:** ▶ Play: ad-free in-app streaming with background play, picture-in-picture, quality picker and resume, plus 📺 Play on TV (Chromecast)
- **1.5:** Fixed YouTube streaming (ships the QuickJS engine yt-dlp now needs to unlock YouTube's streams, with automatic fallback to a safe stream). New **Up next + Autoplay**: when a video ends, a similar one starts after a 5-second countdown, like YouTube. ⏮ / ⏭ in the player, notification, lock screen and headphones

## How updates are built
Every push to `main` runs the GitHub Action, which builds the APKs and publishes a release tagged `build-N`. N is the GitHub run number, and it's also the app's versionCode. The in-app updater compares the two numbers and downloads the APK that matches the phone's CPU.
Keep this repo **public** so the updater can see releases. If you make it private, the updater needs a separate public APK repo.

## Get the APK, option A: GitHub (no PC setup needed)
1. Create a free account at github.com, then click **New repository** and name it `TubeGrab` (Private is fine).
2. On the repo page click **uploading an existing file**, drag in **everything inside this folder** (including the hidden `.github` folder), then click **Commit**.
   - If the `.github` folder doesn't upload from your browser, create the file `.github/workflows/build.yml` by hand with **Add file → Create new file** and paste in its contents.
3. Open the **Actions** tab and wait for "Build APK" to turn green (about 5–8 min).
4. Open the repo's **Releases** (right side of the repo page) and download the APK straight to your phone:
   - `app-arm64-v8a-release.apk` for almost any phone from the last ~8 years (smallest)
   - `app-universal-release.apk` if you're not sure (bigger, works everywhere)

## Get the APK, option B: Android Studio
1. Install Android Studio, then **File → Open** this folder and let Gradle sync.
2. **Build → Build App Bundle(s)/APK(s) → Build APK(s)**, or plug in your phone with USB debugging on and press ▶ Run.

## Install on your phone
1. Copy the APK to your phone (Google Drive, email, WhatsApp to yourself, or USB).
2. Tap it. Android will ask to allow installs from that app (Files/Chrome/Drive), so tap **Settings → Allow from this source**, go back, and tap **Install**.
3. If Play Protect warns you, tap **More details → Install anyway**. It warns because the app wasn't installed from the Play Store.
4. First launch takes ~15 seconds while the download engine unpacks.

## If downloads start failing
YouTube changes often. Open the **Downloads** tab and tap **Update engine**, then try again.

Newer yt-dlp works best on YouTube with a JavaScript runtime (Deno). This app doesn't bundle one because it would add ~90 MB, so yt-dlp falls back to YouTube clients that don't need it. That covers most videos, but occasionally some formats or videos won't be offered. If that becomes a problem, the fix is to bundle an Android arm64 Deno binary as `app/src/main/jniLibs/arm64-v8a/libdeno.so` (youtubedl-android puts that folder on yt-dlp's PATH).

## Fair use
Only download content you have the right to keep (your own uploads, Creative Commons, etc.). Downloading may go against YouTube's Terms of Service. This app is for personal use and isn't meant for the Play Store.

---

# 📦 More apps in this repo

This repo now holds several of Vj's apps. Each folder is its own app with its own APK, and every push builds all of them into the same GitHub Release.

| Folder | App | APK in the release |
|---|---|---|
| `app/` | TubeGrab | `app-arm64-v8a-release.apk` (or universal) |
| `spellbee/` | 🐝 Spell Bee Champ | `SpellBeeChamp-release.apk` |
| `gate/` | 🚪 Gate Remote | `GateRemote-release.apk` |
| `tidy/` | 🧹 Phone Tidy | `PhoneTidy-release.apk` |
| `proshot/` | 📷 ProShot | `ProShot-release.apk` |
| `proshot/` (lab flavor) | 🧪 ProShot Lab | `ProShotLab-release.apk` |

## 🐝 Spell Bee Champ
Kids' spelling bee trainer that works like the real competition.
- **5 levels:** Classroom → School → Regional → National Prelims → National Finals. Score 80% to unlock the next; parents can unlock all.
- **Voice pronouncer** says each word. Kids ask (tap or by voice) for the definition, a sentence, part of speech, language of origin, other pronunciations, or "say it slowly".
- **Spell out loud or type.** The app shows what it heard ("C - A - T") before you **Lock it in**.
- **Competition** (one miss and the bell rings) or **Practice** (keep going). Optional timer: 2 min / 90 sec per word.
- **Ask the pronouncer** on the home screen: "How does the spelling bee work?", "Other ways to pronounce tomato?"
- **Thousands of words per level from Wiktionary.** The **Build word bank** action (Actions tab → Run workflow) downloads Wiktionary, keeps kid-safe words with clean definitions, sorts them into levels by how common they are, and rebuilds the app. Add any word that shouldn't be there to `tools/wordbank/blocklist.txt` and run it again.
- Featured, hand-written words (with pronunciation respellings) live in `spellbee/src/main/assets/words.json`.
- Word data from [Wiktionary](https://en.wiktionary.org), CC BY-SA 4.0.

## 🚪 Gate Remote
Opens the Gatewise gate from a phone that doesn't have Gatewise, by texting the phone that does.
Install the **same APK on both phones** and pick a role on first launch.

**Sender (your phone):** big buttons for Entrance Gate, Pedestrian Gate and Side Pedestrian. A tap texts
`GATE ENTRANCE <code> @lat,lon` to the gate phone and shows its reply ("✅ Tapped Entrance Gate" / "❌ …").
Long-press the app icon to drag one-tap gate shortcuts onto the home screen.

**Gate phone (has Gatewise):** when a text arrives from an allowed number with the right code, it wakes the
screen, opens Gatewise, taps the matching tile and texts the result back. Anything else is ignored.

Safety checks on the gate phone:
- Only allowed numbers, and only with the secret code (both set in the app, never stored in this repo)
- **250 m rule:** the sender's location must be within the radius of the gate (set it once standing at the gate)
- If the phone is locked with a PIN it won't open, and it texts back why

Gate phone setup (the app shows a checklist):
1. Allow SMS. On Android 13+, if Android says "Restricted setting": Settings → Apps → Gate Remote → ⋮ → **Allow restricted settings**.
2. Settings → Accessibility → Installed apps → **Gate Remote** → on.
3. Battery → don't optimize Gate Remote.
4. **Smart Lock → Trusted places → home.** Android doesn't let any app get past a PIN, so this keeps the phone unlockable at home.
5. Use the **Test** buttons: they find each Gatewise button without tapping it.

**Auto-update (1.1+):** every push to `main` builds a new release, and Gate Remote checks for it every 6 hours in
the background (no need to open the app), downloads it and installs it. The first update needs one tap on
**Update**; after that, Android 12+ installs updates silently. If Android still asks, a "Gate Remote update ready"
notification appears. It never updates in the middle of opening the gate.

## 🧹 Phone Tidy
Maps and cleans up phone storage. All analysis runs on the phone: no analytics, ads, or third-party AI/tracking SDKs. Android 11+.

- **Duplicates & similar shots:** groups near-identical photos (copies, re-saves, WhatsApp versions, bursts). The AI picks
  the one to keep (★): sharpest, best exposure, highest resolution, original over WhatsApp copy, and clear faces with
  open eyes (Android's built-in face detector, offline). The rest are pre-selected.
- **Blurry photos:** edge-sharpness check with Low / Medium / High sensitivity.
- **Dark & pocket shots:** almost-black accidental photos.
- **Screenshots** (oldest first), **WhatsApp media** and **Large videos** (over 50 MB), biggest first. Nothing is pre-selected.
- **Storage card:** used / total, plus how much space photos and videos take.
- **Safe delete:** everything goes to Android's trash through the system confirm dialog, and you can restore it for 30 days.
  Tap a tile to select it; long-press to view it full size.
- **Fast rescans:** each photo's analysis is cached, so later scans only check new photos.
- **Updates (1.2): manual only.** "Check for update" talks to GitHub only; nothing runs in the background.

**All files (1.1):** with "All files access" turned on, it also scans every folder (Android/data and /obb are locked by Android):
- **Old app installers (APK)**, pre-selected · **Old downloads** (Download, over 30 days old) · **Big files** (over 100 MB, any type)
- **Duplicate files:** exact copies of documents, music, zips and other files (same SHA-256). The oldest copy is kept.
- **WhatsApp voice notes, audio & docs** · **Empty folders** (standard folders like DCIM and Download are never offered)
- **Recycle bin:** cleaned-up files move to a hidden `.PhoneTidyBin` folder, where you can restore them for 30 days; then
  they're deleted for good. Long-press a file to open it.
- Other apps' caches can't be cleared by any app on Android 11+; use Settings → Apps for that.

**Planned:** AI tags (documents, receipts, memes) with search by text in photos, and Google Drive backup.

**Storage map (1.2):** where all the used space goes: apps, photos, videos, audio, documents, APKs, archives, hidden app
files, other files and Android system.
- **Apps:** each app's size, data and cache, biggest first. Tap one to open its Android page and clear its cache. Needs
  "Usage access", which only reports sizes and can't read app data.
- **Folders:** browse every folder, hidden ones included, sorted by size with % bars and file counts; long-press a file to
  open it. Android/data and /obb are locked by Android and show as 🔒 (that space is counted under Apps).
- **Biggest:** the 300 largest files on the phone.

**Privacy (1.2):** no analytics, ads, or third-party AI/tracking code (ML Kit was removed). The app's only network use is
the manual update check to GitHub, and the in-app **Network activity** list shows every connection it has made.

## 📷 ProShot
A camera that picks its own **custom** pro settings for each shot instead of the phone's default auto. Android 10+.
Photos go to `Pictures/ProShot`; nothing is uploaded, no analytics. The only network use is the manual "Check for update".

**Smart Pro mode** reads the scene ~4 times a second and decides:
- **Scene:** night (handheld / steady), low light, backlit, portrait (face found), action (moving subject),
  bright landscape, close-up or standard.
- **Shutter:** the slowest speed that stays sharp, worked out from the gyroscope's hand-shake reading, the lens
  focal length and pixel size (and lens stabiliser). Faster for moving subjects (1/500–1/1000) and faces (1/125).
  On a tripod or table it allows long exposures (up to 2 s).
- **ISO:** the lowest that reaches the right brightness, so noise stays down; capped at 3200 except at night.
- **Exposure bias:** −0.7 EV for backlit skies, −0.3/−0.5 EV at night, +0.3 EV for dark faces.
- **Colour & tone (phones that allow it):** slightly warmer for portraits, cooler under orange street lights,
  and a custom tone curve that lifts shadows in backlit and dark scenes.
- **Processing:** high-quality noise reduction, lens-aberration and tone mapping; sharpening switched off above ISO 1600.
- **Moving subjects (1.1):** spots a subject moving within the frame even while you follow it, switches to
  1/500–1/1000 s, lets ISO go higher (a little grain beats blur) and fires instantly with continuous autofocus.
  Handheld shots never go slower than 1/60 s (1/250 s if anything in the frame moves). **🏃 Action lock** forces
  1/1000 s for kids, pets, sports and cars.
- **People in shade (1.2):** a group under a roof or tree with bright sky/arches behind is exposed for the people
  (+0.3 EV) while the tone curve holds back the bright background, instead of darkening everything.
- **Level guide (1.2):** a line in the middle turns green when the phone is straight, and a hint appears when the
  phone is pointing up (walls and poles would lean).
- **Shake guard + ×3:** waits up to 0.7 s for a steady moment, shoots a burst of 3 and keeps the sharpest frame.
- Tap the scene card to see **why** each setting was chosen.

**👤 Portrait (1.3):** keeps one person sharp and blurs the background **and the other people**. It picks the
biggest face (amber box), or the person you tap. Works for people far away too: it crops around the chosen person
before looking for them. The blur is lighter near the person's feet and stronger farther away, like a real lens.
Light / Medium / Strong. The original is saved next to the `_portrait` copy. Runs entirely on the phone using
MediaPipe's selfie-segmentation model (Apache 2.0) through TensorFlow Lite. No Google Play services, no network.

**1.6 (from the first Lab test on a Galaxy S23):** portrait mode fixed (the model used a MediaPipe-only layer;
it's now rewritten to standard TensorFlow Lite layers, same output); waits for exposure to settle after zooming
(10× shots were ~2 EV dark when the lens switched); when Smart's shutter matches the phone's own pick it keeps the
phone's HDR/colour processing and only adds its EV bias; highlights protected earlier (−0.3 EV); Lab's phone-auto
comparison now lets exposure settle after manual steps.

**🧪 ProShot Lab (1.5):** a separate test app (green icon, installs next to ProShot) for tuning. One tap on
**Start full test** runs every option the phone supports by itself: Smart (×3 and single), 🏃 Action lock, portrait
light/medium/strong, manual (same as Smart, ±1 EV, white-balance presets, focus at infinity), each zoom step and RAW,
optionally also shooting the phone's own auto for comparison. Each shot logs what the app saw, what it chose and why,
the camera's actual result metadata, timings, sharpness, portrait masks and small preview copies. At the end it deletes
every test photo from the gallery and saves one zip to `Download/ProShotLab/` (shown on screen, plus a Share button).

**Manual mode:** ISO, shutter (up to 4 s), manual focus and white-balance presets, with a live light meter.
It starts from Smart Pro's last choice so you can fine-tune it.

**Also:** tap to focus + expose (double-tap to reset), RAW (DNG) + JPEG on phones that support it, live histogram,
rule-of-thirds grid, 0.5×–10× zoom steps (Android 11+), front/back camera, and a "This camera" panel (ⓘ) showing what
the phone's camera hardware allows. Phones without manual camera control still get Smart Pro's scene picks through
exposure compensation and high-quality processing.

## 🔐 Signing key
All apps in this repo are signed with one private key that lives **only** in the repo's encrypted secrets
(Settings → Secrets and variables → Actions): `SIGNING_KEY_B64` (the keystore, base64) and `SIGNING_KEY_PASSWORD`.
It is never committed. Keep the backup copy safe: without it, new builds can't update the apps already on the phones.

The apps were first signed with an older key that was committed here by mistake (so it's public). Builds now use
Android **key rotation**: each APK carries a proof, signed by the old key, that the new key replaces it. Phones on
Android 9+ install the new builds as normal updates (no reinstall, no lost data) and from then on refuse any APK
signed only with the old key. Only install these apps from this repo's Releases.

Builds fail with "Add the SIGNING_KEY_B64 and SIGNING_KEY_PASSWORD secrets" if the secrets are missing.
Local Android Studio builds still work; release APKs are just left unsigned unless `VJ_KEYSTORE` / `VJ_KEY_PASSWORD` are set.
