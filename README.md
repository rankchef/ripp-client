# ripp-client

[RIPP](https://github.com/rankchef/ripp-server) (RIPP is Peer-to-Peer) is a small file-sharing system. Peers exchange file bytes directly. A tracker introduces them and remembers who has which file, but it never stores the file itself.

This repository is the **client**: the program that owns a file, publishes it, and connects to other peers. The tracker is a separate service, [ripp-server](https://github.com/rankchef/ripp-server).

## What the client does

A shared file is a **rip**. Publishing one does three things:

1. Split the file into chunks and hash each chunk with SHA-256. The default chunk size is 262,111 bytes, which leaves 33 bytes for the response header inside a 256 KiB data-channel message.
2. Register the filename, size, chunk size and ordered chunk hashes with `POST /rips/create`. Every publication gets a new ID, even if you select the same file again. Seeding a completed download keeps its original ID. [Tracker API](https://github.com/rankchef/ripp-server)
3. Save or update the returned rip ID and local file path in the shared seeding database, `%LOCALAPPDATA%\RIPP\seeding.db` on Windows or `~/.ripp/seeding.db` when `LOCALAPPDATA` is unset. Each row is keyed by the tracker base URL and rip ID.

The desktop client announces its verified files on one WebSocket per tracker. Databases from before the shared seeding database stay on disk. Republishing or downloading with this version adds an entry to the shared database.

Select a file in **Seeding** and choose **Remove seed** to stop uploading that rip and remove its saved seeding record. The file stays on disk.

After sending an announce, the client reads the tracker's `announceResult` reply. Accepted rips show **Seeding**. Rips in the `missing` list show **Rip missing from tracker** and are retried after a minute. The tracker can accept the remaining rips in the same batch. With an older tracker that sends no reply, the client checks the IDs individually and shows **Announced (unconfirmed)** for the rips it sends.

## Downloading and sharing verified chunks

A download can also upload its verified chunks while it is running. Pause the job to stop partial sharing. The desktop status shows when verified chunks are shared. Resume rechecks the saved ranges before advertising them. Completion moves the partial file and registers the final path for normal seeding.

On a swarm-capable tracker the client discovers up to four simultaneous sources through `GET /rips/{id}/peers`. It selects rare chunks first, randomizes ties and reserves each chunk once. Upgraded channels use the `ripp/2` protocol, exchange availability and allow two outstanding requests. Older channels use one request at a time. The coordinator budgets 8 MiB for requested payloads and rejects individual chunks above that limit. After 45 seconds without progress, the desktop queue retains verified data and retries later.

To disable partial sharing and use only complete sources, restart the client with the JVM option `-Dripp.disableSwarm=true`. This also works against a tracker running the new protocol. Older trackers automatically use complete-source discovery.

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

The client is a Java 24 Maven project. It uses Jackson for JSON, SQLite for the local rip list, and [webrtc-java](https://github.com/devopvoid/webrtc-java) for peer connections. The tracker field starts with `http://34.118.24.236:7070/`. Set `RIPP_TRACKER_BASE_URL` to change that default.

## Desktop seeding and downloads

Run `mk.ripp.Main` with no arguments to open the desktop app. It verifies saved files and starts seeding them on their original trackers. Missing or changed files are shown in the **Seeding** tab. The app reconnects and refreshes announcements while it is open.

Choose **Publish rip** to pick a file and enter the tracker URL. You can set the chunk size to any whole number of bytes from 1 to 262,111. The tracker receives the filename, size and chunk metadata. RIPP splits responses as needed to fit the negotiated message limit, including the nine additional bytes for request identification on upgraded channels.

Enter a **Rip name** when publishing to give the rip a title on the tracker. The field is optional and accepts up to 120 characters. Downloads use the original filename by default.

Copy a rip URL from the publish dialog or the **Seeding** tab, then paste it in **Add download** and choose a destination. A rip URL looks like `https://exampletracker.com/rip/123e4567-e89b-12d3-a456-426614174000`. The app uses it to identify the tracker and rip. The queue survives restart and completed downloads seed under their original rip IDs. Use **Pause** to keep a download paused across restarts, and **Resume** to continue it. Removing a job from the queue leaves its saved chunks on disk.

The desktop app keeps partial files in the selected folder, records verified chunks in per-tracker databases, and saves the queue in `%LOCALAPPDATA%\RIPP\download-queue.db`. Existing queued downloads keep their saved progress. Completed rips are saved in the shared seeding database.

**Save as** defaults to the original filename. Edit it to save a local copy under another name. If that name is already in use in the destination folder, choose a different name or folder.

## Windows x64 package

The installer registers `ripp://seed` and `ripp://download?url=<encoded rip URL>` for your Windows account. The catalogue opens Publish rip or prefills Add download in the desktop app. Verify the tracker before confirming. If you run a portable copy, close it before opening links with the installed version.

On Windows x64 with Maven and a JDK with `jpackage`, run `./packaging/Build-WindowsPackage.ps1` from the client directory. It writes `target/RIPP-Windows-x64.zip` with the Java runtime, SQLite, and Windows WebRTC libraries.

Extract the ZIP and open `RIPP/RIPP.exe`. Keep the full folder together so the launcher can access its bundled Java runtime and libraries. To install a copy, run `./Install-RIPP.ps1` from the extracted package. To upgrade, close RIPP and rerun the installer from the new package. To remove the installed app while keeping transfer data, close RIPP and run `./Install-RIPP.ps1 -Uninstall`.
