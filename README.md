<div align="center">

  <img src="https://nuvio.tv/assets/nuvio-app-logo-wordmark.webp" alt="Nuvio" width="320" />

  <h1>NuvioMobile-LocalNZB</h1>

  <p>
    Android fork of <a href="https://github.com/NuvioMedia/NuvioMobile">NuvioMobile</a> with direct local <code>.nzb</code> import and streaming — <strong>no indexer required</strong>.
  </p>

  <a href="https://github.com/JustEbu/NuvioMobile-LocalNZB/releases/tag/latest-local-nzb">Latest APK</a> ·
  <a href="https://github.com/JustEbu/NuvioMobile-LocalNZB/actions">GitHub Actions</a> ·
  <a href="https://github.com/NuvioMedia/NuvioMobile">Upstream NuvioMobile</a>

</div>

## What's different in this fork

- **Open local `.nzb` files directly** from the **Search** screen (and as a fallback inside **Settings → Usenet**).
- **No indexer needed:** uses the built-in `nuvio-usenet-engine` (unmodified) together with your locally configured NNTP provider(s).
- **Recent NZBs list:** keeps recently opened `.nzb` files locally (max. 30 entries / 50 MB per file / 150 MB total) for quick replay or deletion.
- **Safe & lightweight:** serves the selected NZB via an ephemeral `127.0.0.1` token URL with streaming I/O, atomic imports, magic-byte format hints (`.gz`/`.zip`/`.rar`/`.7z`/`.pdf`), and `XmlPullParser` validation with external DTDs disabled.
- **Android only:** iOS is not modified (local NZB support is stubbed out on iOS).

## Get the APK

- Download the latest build from **[Releases → `latest-local-nzb`](https://github.com/JustEbu/NuvioMobile-LocalNZB/releases/tag/latest-local-nzb)** *(never expires, updated automatically by GitHub Actions)*.
- In the app, go to **Settings → Usenet** and add at least one **NNTP provider** (no indexer required).
- Open the **Search** tab and tap **„NZB-Datei öffnen“**.

For the original unmodified app (Google Play / iOS via AltStore or SideStore), please use the official **[NuvioMedia/NuvioMobile](https://github.com/NuvioMedia/NuvioMobile)** repository.

## Build from source

### Option 1: GitHub Actions (no local SDK required)

1. Go to **[Actions → Build LocalNZB APK](https://github.com/JustEbu/NuvioMobile-LocalNZB/actions/workflows/build-local-nzb.yml)**.
2. Click **Run workflow** on branch `cmp-rewrite`.
3. Download the APK from the `latest-local-nzb` release or from the workflow artifacts (retained for 90 days).

### Option 2: Local Android build

Requires Android Studio and the Android SDK.

```bash
git clone https://github.com/JustEbu/NuvioMobile-LocalNZB.git
cd NuvioMobile-LocalNZB
./gradlew :androidApp:assembleFullDebug
