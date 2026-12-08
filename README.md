# ripp-client

[RIPP](https://github.com/rankchef/ripp-server) (RIPP is Peer-to-Peer) is a small file-sharing system. Peers exchange file bytes directly. A tracker introduces them and remembers who has which file, but it never stores the file itself.

This repository is the **client**: the program that owns a file, publishes it, and connects to other peers. The tracker is a separate service, [ripp-server](https://github.com/rankchef/ripp-server).

## What the client does

A shared file is a **rip**. Publishing one does three things:

1. Split the file into 512 KB chunks and hash each chunk with SHA-256. Those hashes are how a downloader later checks that a chunk is intact.
2. Register the filename, size, chunk size and ordered chunk hashes with `POST /rips/create`. The tracker returns the existing rip ID when the size, chunk size and hashes match, or assigns a new ID for new content. [Tracker API](https://github.com/rankchef/ripp-server)
3. Save or update the returned rip ID and local file path in the CLI's `data/seeder.db`, so the peer can serve the selected file.

Once the client is running it opens a WebSocket to the tracker and **announces** the ids it has. The tracker uses that announcement to record this peer as a seeder. Announcements are availability only; the file bytes stay on disk here.

## Talking to another peer

Peers do not connect to each other by address. The tracker forwards WebRTC signaling, and the file moves over a WebRTC data channel.

- A downloader creates a peer connection and a data channel, then sends an **offer** (the local session description) to a seeder through the tracker.
- The seeder applies that offer, creates an **answer**, and sends it back through the tracker.
- When the data channel opens, the two peers have a `PeerChannel` and can transfer chunks without the tracker in the path.

Each attempt waits up to 30 seconds. If the answer or the data channel never arrives, the client drops that attempt and closes the peer connection. A late answer for an attempt that already timed out is ignored.

## Layout

| Package | Role |
| --- | --- |
| `mk.ripp.file` | Chunk a file and hash each chunk |
| `mk.ripp.rip` | Publish a file: validate metadata, register it, save it locally |
| `mk.ripp.store` | SQLite record of rips this peer has on disk |
| `mk.ripp.tracker` | HTTP create call, and the WebSocket for announce / offer / answer |
| `mk.ripp.peer` | WebRTC connections, seeding, and downloading |

The client is a Java 24 Maven project. It uses Jackson for JSON, SQLite for the local rip list, and [webrtc-java](https://github.com/devopvoid/webrtc-java) for peer connections. The CLI uses `http://34.118.24.236:7070/` by default. Set `RIPP_TRACKER_BASE_URL` to use a different tracker.

## Catalogue download handoff

The Windows installer stores the trusted catalogue URL in its application image. For a developer launch, set `RIPP_CATALOGUE_BASE_URL` or the JVM property `-Dripp.catalogueBaseUrl=...`. Each catalogue tracker URL must be reachable from the peer's PC. The client resolves the tracker and rip IDs through the catalogue, then uses that tracker for metadata and signaling.

With the compiled client and its dependencies on the classpath, launch a link directly in PowerShell:

```powershell
$env:RIPP_CATALOGUE_BASE_URL = 'http://localhost:7080/'
java -cp '<client classpath>' mk.ripp.Main 'ripp://download?trackerId=<tracker-id>&ripId=<uuid>'
```

Add `--inspect-download` before the URI to print the resolved tracker and file details for a local check. The desktop window asks for a destination before transferring and defaults to the user's Downloads folder. It keeps partial progress under the selected folder and tracks it in per-tracker databases under `%LOCALAPPDATA%\RIPP`. After a successful download, the open window lets the client seed the file. The legacy CLI continues using its working-directory databases.

## Windows x64 package

On Windows x64 with Maven and a JDK with `jpackage`, run `./packaging/Build-WindowsPackage.ps1` from the client directory. It writes `target/RIPP-Windows-x64.zip` with the Java runtime, SQLite, and Windows WebRTC libraries.

Extract the ZIP, open PowerShell in the extracted `RIPP-Windows-x64` folder, and run `./Install-RIPP.ps1 -CatalogueBaseUrl 'https://your-catalogue.example/'` with the catalogue's actual URL. The installer registers the `ripp:` handler for the current Windows user. The installed `RIPP.exe` opens the configured catalogue when launched directly. `RIPP-CLI.exe` opens the interactive commands. To upgrade, close RIPP and rerun the installer from the new package. To remove the launcher and handler while keeping transfer data, close RIPP and run `./Install-RIPP.ps1 -Uninstall` from the extracted package.

A local Windows smoke test used the live tracker and two client peers. Bob retried after a zero-seeder response, interrupted after the first verified chunk, resumed into a chosen folder, and obtained the same SHA-256 as Alice's multi-chunk source. Separate checks saved an empty file with a Unicode name and used the packaged launcher to resolve the same UUID under two tracker IDs. The ZIP passed local installation, upgrade, and removal checks. The release test still needs an uninterrupted browser-to-client run on a clean Windows profile.
