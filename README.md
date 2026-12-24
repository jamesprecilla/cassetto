# Cassetto

One folder of a computer at home, to look into and fill from your phone and from the browser. No accounts, no database, no cloud: the files stay ordinary files in an ordinary folder.

*Cassetto* is Italian for "drawer". The interface is in Italian.

![The web page: folders and files, with buttons to upload, download, rename and delete](docs/web.png)

- **Small.** The server is one Go program without dependencies, in an empty container.
- **It opens almost everything.** The Android app shows documents, spreadsheets, pictures, video and audio by itself. What a phone can't read is converted by the server.
- **It works offline.** Files and folders you choose stay on the phone and are kept up to date.
- **Careful with your files.** Nothing is overwritten: a second `photo.jpg` becomes `photo (1).jpg`. What you delete stays in a trash for 30 days.

| | |
|---|---|
| documents and slides | pdf, docx, doc, odt, rtf, pptx, ppt, odp |
| spreadsheets | xlsx, xls, xlsb, ods, csv, tsv |
| data and text | json, jsonl, markdown, html, code and any other text file |
| pictures | jpg, png, heic, avif, webp, gif, svg, tiff, psd, raw photos |
| video | mp4, mov, mkv, webm |
| audio | mp3, m4a, flac, wav, ogg, opus, aiff, caf |

## Install the server

You need [Docker](https://docs.docker.com/get-docker/) with Compose v2.

```bash
git clone https://github.com/jamesprecilla/cassetto
cd cassetto/server
cp .env.example .env    # then write the password and the folder in it
docker compose up -d --build
```

| In `.env` | |
|---|---|
| `CASSETTO_PASSWORD` | at least 8 characters |
| `CASSETTO_FILES` | the folder to serve |
| `CASSETTO_USER` | who owns that folder: `id -u` and `id -g`, like `1000:1000` |
| `CASSETTO_BIND` | the address to listen on; with `127.0.0.1` only that computer can connect |
| `TZ` | time zone of the dates in the trash |

Then open `http://<address>:8098`. Any user name works, only the password counts.

**Don't open the port to the internet.** Cassetto speaks plain HTTP, so the password must travel on a network that protects it. The easy way is [Tailscale](https://tailscale.com): put the Tailscale address of the computer in `CASSETTO_BIND`. The other way is a reverse proxy with HTTPS in front of it. On plain HTTP the app only connects to private addresses (home network, Tailscale).

## Install the app

You need JDK 17, the Android SDK and a phone with Android 10 or later.

```bash
cd android
./gradlew assembleRelease
```

Copy `app/build/outputs/apk/release/app-release.apk` to `server/app/cassetto.apk`, then open `http://<address>:8098/app` on the phone. That page needs no password: it only has the app.

- To have the address already written at the first start, put `cassetto.address=http://<address>:8098` in `android/local.properties`.
- The app is signed with the debug key of the computer that builds it. To update it from another computer, uninstall it first.

### Build and publish in one command

`./deploy.sh` builds the app and sends app and server to another computer over ssh; `./deploy.sh server` sends only the server. Copy `deploy.env.example` to `deploy.env` and write where. The `.env` on the server is never touched.

## Good to know

- Names that start with a dot are hidden. The trash is `.cestino`, inside the folder: to get something back, move it out of there.
- "Share" from any Android app can save to Cassetto. Uploads go on with the screen off.
- Video and audio start right away, without downloading the whole file. Of the other files a copy stays in the cache of the phone for a week.
- Offline copies are updated when you open the app, and about every 3 hours on Wi-Fi. Without a connection you can open them, but not upload, rename or delete.
- Previews work for files up to 150 MB, one conversion at a time.
- The web page opens what the browser can open; the converted previews are only in the app.

## How it is made

- `server/main.go`: the server. Every access goes through Go's `os.Root`, so not even a symlink can lead out of the folder.
- `server/office.go`: the conversions, with LibreOffice, ImageMagick and libsndfile. They run in a second container that sees neither the files nor the password and has no internet: it receives a document and gives back the result.
- `android/`: the app, in Kotlin and Compose.
- `mac/cassetto`: optional. I keep a copy of the folder on my Mac with [Mutagen](https://mutagen.io), in a session called `cassetto`; this script says if it is disconnected or has conflicts.

```bash
cd server && go vet ./... && go test ./...
cd android && ./gradlew testDebugUnitTest
```

The comments in the code are in Italian.

## License

[MIT](LICENSE). The icons of the app are [Material Symbols](https://fonts.google.com/icons) by Google, under the Apache 2.0 license.
