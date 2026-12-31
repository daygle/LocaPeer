# LocaPeer

A private, peer-to-peer location sharing Android app built on the [Nostr](https://nostr.com) protocol. No accounts, no central server, and no tracking. Nostr relays route events between devices, but all location data, messages, and control payloads are end-to-end encrypted before they leave your device - every event is then gift-wrapped (NIP-59), so relays see only opaque ciphertext under a one-time key, not who sent it or what kind of event it is.

## Get LocaPeer

Install LocaPeer from [Google Play](https://play.google.com/store/apps/details?id=com.locapeer). It runs on Android 8.0 and later.

Bug reports and feature requests belong in [GitHub Issues](https://github.com/daygle/LocaPeer/issues).

## Features

- **Real-time Location Sharing** - Broadcast your location on a configurable schedule or continuously; contacts see your live position on an interactive map. "Live View" (kind 1060) automatically boosts your update cadence while a contact has your pin selected on their map. A boost lasts at most 15 minutes per viewing session; the viewer then sees "Live updates reached their time limit." with a **Resume** button to start another. Boosting your own updates can be turned off in Settings, and the live interval can be set to 5, 10, 15 or 30 seconds (never faster than 15 while the phone is still or Battery Saver is on). Live-only points are sent once and never queued for an offline relay.
- **Motion-Adaptive Heartbeats** - Update frequency scales automatically with your activity (vehicle/running/cycling/walking/stationary), detected by a custom GPS speed engine fused with Android Activity Recognition, saving power during low battery and while stationary without sacrificing accuracy. Per-motion intervals are user-tunable (Settings → Location → Update Cadence) with sensible defaults from the engagement table below.
- **Detailed Trail** - The phone gets a location more often than it sends one. Those in-between positions travel with the next update, so the trail follows the bends of the road instead of cutting across them, without extra GPS use or messages.
- **Sender-Side Quality Gates** - Share only fixes within a configurable accuracy radius (SOS is never gated), but keep every attempt in local history with its accuracy, fix age, provider and reject reason. A coarse fix is marked rejected instead of disappearing, so a gap in the shared trail can be explained after the fact. A separate history-only accuracy filter and a minimum-distance spacer declutter the timeline without deleting anything.
- **Modern End-to-End Encryption** - Every event is sealed and gift-wrapped (**NIP-59**) for its one recipient, using **NIP-44 v2** (ChaCha20-HMAC-SHA256) with full support for the standard bucketing padding scheme and extended length payloads (>64KiB, a LocaPeer extension so an image fits in one event), checked against the official NIP-44 test vectors, so relays store only opaque ciphertext and cannot read your location or message content, or even tell who sent an event or what kind it is.
- **Per-Contact Privacy Controls** - Choose `EXACT` or `SUBURB` precision per contact, and `SEND`, `RECEIVE`, `SEND_RECEIVE`, or `NONE` for the relationship role independently. Set independent location and message retention windows; old data is automatically purged from your contact's device via encrypted remote purge requests.
- **Privacy & Live-Mode Settings** - Opt-in/out of "Allow Live Boost" (speed up updates when watched) in Settings → Location. Viewing a contact always asks for faster updates; whether they are sent is the contact's own "Allow Live Boost" choice. Turn on "Notify When Watched" (Settings → Privacy) to be told when a contact you share your location with selects your pin on their map, with Live Boost on or off.
- **Pause Sharing Per Contact** - A per-peer toggle that overrides the role and stops you from broadcasting to one specific contact without touching the rest. Pausing ends any temporary share with that contact - the pause is the authoritative gate. The contact's app is told (kind 1072), so it doesn't raise a missed-location alert for the deliberate gap.
- **Sharing Schedules** - Define time-of-day and day-of-week rules (global or per-contact) to control when your location is broadcast automatically.
- **Role-Based Sharing** - Each contact relationship is independently configured as `SEND`, `RECEIVE`, `SEND_RECEIVE`, or `NONE` (messaging only). Roles can be changed at any time via in-app requests.
- **Notification Controls** - Toggle message notifications (including reactions to your messages) and tracking alerts (geofence, proximity, missed location) app-wide, mute any chat or circle individually (a bell indicator shows on muted conversations; mute is in each chat's overflow menu), and set quiet hours that silence both categories during the window you pick. Each chat or circle has one notification that lists its unread messages, with Reply and Mark Read (both hidden while app lock is on, and both need the phone unlocked). SOS alerts bypass every toggle and quiet hours.
- **Notification History** - Settings → Notifications → Notification History lists the alerts that were shown (SOS, geofence, proximity, arrival, missed-location, tracking, contact requests and supervision), newest first with their date and time. Alerts held back by quiet hours or a switch are not listed, and messages stay in their chats. Entries are kept in the encrypted database for 30 days, or for your location history retention if that is shorter, up to 1,000. Swipe one left to delete it, or clear them all with the bin icon. Those about a contact go when the contact is removed or has their location deleted.
- **SOS Alerts** - One-tap emergency broadcast delivers your current coordinates as a high-priority notification exclusively to contacts you have designated as SOS contacts. If there is no new fix yet, the last known position goes out first, with how old it is. An SOS that arrives late, because either phone was off or offline, still alerts and shows its time. A contact who raised an SOS is on the map until it ends, or for a day after the last alert, even if you don't otherwise receive their location. When the SOS is switched off, or someone stops being an SOS contact during it, they are told, and the red pin and the alert go. If an SOS doesn't start, or no relay has taken an alert (within 15 seconds of the start, or for a minute after that), the map and the ongoing notification say so, and the map gives the reason: no location, no connection or no SOS contacts.
- **Geofencing** - Set circular zones by tapping the map, entering coordinates, or searching for an address (with the geocoding opt-in enabled), draw polygon areas, pick the colour each area has on the map, or import and export areas as GeoJSON or KML (an area made of several polygons is imported as one area per polygon), and receive enter, exit, or both alerts when a tracked contact crosses the boundary. Notification actions let you message or open the map directly. The contact's phone sends its position as soon as it comes to rest, and again if that position becomes much more accurate in the next few minutes, so an arrival doesn't wait for the next stationary update.
- **Arrival Announcements** - Tell chosen contacts when you arrive at or leave one of your own geofence areas ("Notify Contacts" in the area's menu), with an optional schedule. They get the area's name and the time (kind 1077), never its position, and don't need to receive your location. A crossing is confirmed by a second fix at least 30 seconds later so passing by isn't announced. Works while location sharing is on and inside your sharing schedule; contacts you have paused aren't told.
- **Proximity Alerts** - Get notified when a contact comes within a configurable radius of your current position. Like geofence alerts, they can have a schedule, and optionally report a contact who is already there when it starts.
- **Missed-Location Alerts** - Opt in per contact to be notified when someone you track goes silent for noticeably longer than their expected update interval. A planned gap - the contact paused sharing with you, switched location sharing off, or is outside their sharing schedule - is announced by their app and doesn't raise an alert (except for a device you supervise).
- **Encrypted Messaging** - Fully private direct messages with delivery receipts (SENDING → SENT → DELIVERED → READ), end-to-end encrypted read receipts via `READ_RECEIPT` (kind 1048), and real-time typing indicators. Long-press a sent message for a delivery-status sheet; long-press any message to delete locally, on the recipient's device, or both (NIP-09).
- **Custom Relays** - Add your own private or community Nostr relays to the connection set. Custom relays can be toggled independently, allowing you to route data exclusively through infrastructure you trust or control. Relays that require [NIP-42](https://github.com/nostr-protocol/nips/blob/master/42.md) authentication are answered automatically with this device's key. A [LocaPeer Relay](https://github.com/daygle/locapeer-relay) asks for it before handing over gift-wrapped events, so only their recipient can fetch them, and in private mode before accepting a connection at all.
- **Replies, Edits & Reactions** - Long-press or swipe a message to reply with a quote of it, in 1:1 chats and circles. Long-press any message to react with an emoji (kind 1070). Long-press one of your own text messages to edit it; the change reaches the contact or every circle member and the bubble shows "Edited". Older app versions still get a reply as plain text (the quote link is a separate event, kind 1074, or an extra field in the circle message they ignore) and keep the original text of an edited message (kind 1073). Only the author can edit, and only text messages.
- **Rich Media Messages** - Send images from the system Photo Picker or the camera (downscaled and compressed to at most 150 KB), voice notes (auto-stopped at 10 seconds), files of any type up to 100 KB, and one-tap location pins (rendered as tappable cards that open the map). The attach menu and the recording timer show these limits before you send. Up to 10 photos or files can be picked at once. They open in a preview first, where any can be left out and a caption can be added. It is sent with the photo or file and shown under it; if anyone in the chat is on a version that can't show that, or the caption is over 1,000 characters, it goes out as the next message instead. Text, links, photos and files can also be shared into LocaPeer from other apps, up to 10 photos or files at once: pick a contact or circle, then confirm. Each goes out as its own message, and a caption goes with the first. Long-press a message to copy its text or save its photo, voice note or file to the device. Photos sent from the photo picker are re-encoded, which drops hidden details such as where they were taken; photos sent as files are unchanged, and the menu says so. Media is compressed and base64-encoded inside the message, and each recipient gets their own individually gift-wrapped copy.
- **Temporary Sharing** - Share live location per contact for 15 min / 1 h / 3 h / 6 h / 12 h / until tomorrow 8 am. The window is enforced by a one-shot WorkManager job and stops automatically without further user action. Active temporary shares are listed at the top of Settings, where each can be stopped early. A temporary share overrides your sharing schedules (overall and per contact), but not location sharing being switched off.
- **Remove Contact** - "Remove Contact" tells the contact's device (`PEER_REMOVED`), so you disappear from each other's contacts, and the chat, location history and shared circle membership are deleted on both devices. "Remove and Delete Circle Messages" also sends `DELETE_MY_MESSAGES` and `DELETE_MY_LOCATION`, which deletes the messages you sent in circles from their device too.
- **Group Chats (Circles)** - Create client-side groups of existing contacts, send text, images, voice notes, files and location pins to every member at once. There is no shared group key: each member receives an individually gift-wrapped copy carrying the circle's id, name, member list and creator, so a circle materialises on every member's device automatically. The creator signs each version of the circle's name and member list, and every member forwards that signature, so recipients can check who created a circle and an older or replayed message can never roll its membership back. Leaving a circle (kind 1076) notifies the creator to update membership. The creator can delete a circle on their own device only, or for every member (kind 1071), which removes it from each member's device. A member the creator removes gets the same notice, so the circle disappears from their device too instead of lingering; a notice that arrives before the circle itself is held and applied once the circle's creator is proven. Your own messages show the same delivery icons as in a 1:1 chat, for the member who is furthest behind; tap the time to see each member, or to send again to those whose copy failed. Someone who left the circle before their copy arrived no longer counts. Members on older versions stay at "Sent". Recipients can pin a location, see the sender of each bubble (unlike 1:1 chat) and use the same delete / long-press affordances.
- **Conversation Management** - Search by name, or by the text and file names of every stored message (tap a result to open the chat there); sort by date / name / unread. Sub-tabs for Chats / Circles / Archived. Swipe a chat or circle right to archive / unarchive it, or a chat left to delete it (with local / both options). Long-press to multi-select and bulk mark read or unread, archive, or delete.
- **Location History** - Browse a contact's (or your own) past location data day-by-day, on an interactive OpenStreetMap view or as a list of stops and trips (when, how long, how far) that expand to the individual readings, each of which can be opened on the map. Getting out to walk for at least 5 minutes between two drives, such as a visit to a shop, gets its own row. An adjustable time-of-day range narrows the day. DST-aware day bounds (a 23 h or 25 h day stays anchored to local midnight), optional distance-thinning and accuracy filters declutter the trail, and street-address lookup is available as an explicit opt-in (off by default, since it queries the device geocoder).
- **Supervised Mode** - Lock Settings behind remote Nostr-based approval. Supervised devices register with a supervisor via a two-sided consent handshake; unlock requests are approved or denied in real time with no static PIN to compromise. While supervised, location to the supervisor can't be paused, scheduled away or reduced to approximate precision.
- **Application Lock** - Require biometric or device-credential authentication at launch, with a configurable re-lock grace period (immediate / 30 s / 1 min / 5 min). The lock tracks whole-process backgrounding, not per-Activity stop, so a transient system dialog does not lock you out mid-task.
- **Support LocaPeer** - Optional tips through Google Play billing, under Settings → Support LocaPeer. A tip unlocks nothing and can be given more than once. The three one-time products (`tip_small`, `tip_medium`, `tip_large`) and their prices are set up in Play Console; the screen offers whichever are active, cheapest first.
- **Theme & Material You** - Light, dark, or follow-system theme with an independent toggle for Material You dynamic colours (Android 12+).
- **Customizable Navigation & Units** - Choose which bottom-navigation tabs appear, reorder them, and set the screen shown on launch. Distances, speeds, elevation, and clock format follow your metric/imperial and 12/24-hour preferences, with sensible defaults taken from the device locale.
- **Customizable Map** - Pick your map starting point (current location, fit-to-all contacts, a fixed location picked on the map, or restore the last position), set the default zoom level (3 - 18), and choose a pin colour from 12 preset swatches and an emoji to show in place of your initial. Turn the map with two fingers, and slide them up or down (or press the 3D button) to lean it back for a 3D view. The compass lays it flat again with north at the top, and switching off "Allow Map Rotation and Tilt" keeps it that way. A button on the map switches between light and dark styles (OpenStreetMap tiles, darkened on the device); until you use it, the map follows the phone. The map remembers that choice and the 3D view. No third-party API key is needed.
- **Relay Status & Queue Visibility** - A live Connected / Disconnected chip on the map reflects any-relay-up state. Settings → Connection shows each relay's connection state, with the reason and next retry time when it is disconnected (Relays), and lists every event still waiting in the per-relay outbox (Queued Messages), with a Flush Now button. Failed sends are parked in a per-relay pending-events table and retried with exponential backoff so a transient network blip doesn't drop a relay-bound event.
- **Localization** - Translated into 50+ languages with an in-app language picker (the system per-app language setting on Android 13+; AppCompat provides the same on older versions).
- **Backup & Restore** - Export and selectively restore your identity, contacts (with their proximity alerts), geofences, and settings to a local JSON file, optionally password-encrypted (AES-256-GCM with a PBKDF2-HMAC-SHA256 derived key). Newly created accounts are gently nudged to back up their private key during onboarding, before anything that could be lost exists.
- **Screenshot Protection** - `FLAG_SECURE` is set app-wide, blocking screenshots and screen recordings of every screen (maps, private key, profile QR included).

## Settings

Settings are organised into focused sub-screens reached from a category list, ordered roughly by how often each is used (most-used first). The top-level **global settings** menu lists:

1. **Location** - sharing on/off, update cadence, live update interval, sharing schedule, live-boost toggle, a sharing accuracy limit, and a "Save Battery With Motion Detection" prompt when the Physical activity permission is missing
2. **Geofences** - manage your own arrival/departure zones
3. **Privacy** - notify when tracked or watched, the address look-up opt-in, and whether others see your read receipts and typing
4. **Notifications** - message/tracking-alert switches, quiet hours and notification history
5. **Map** - starting point, zoom level, map rotation and tilt, pin colour and emoji
6. **Security** - application lock, permissions, supervised mode, and "Delete Identity & Erase All Data" (a full local wipe that regenerates the keypair and restarts in onboarding; contacts are not notified, except a supervisor, who gets a best-effort notice)
7. **Appearance** - theme, dynamic colour, navigation, start page
8. **Language** - in-app language picker
9. **Units & Display** - units (Metric, Imperial, or UK: mph with metres) and clock format
10. **Connection** - relays, their connection status, and queued messages
11. **Retention** - how long location data and messages, your own included, are kept on this device. A cleanup once a day deletes what is older. Shortening a retention, like clearing everything, asks first
12. **Backup & Recovery** - export/restore identity, contacts, geofences and settings (including appearance, application lock, map, relay and notification/quiet-hours settings - anything not in an older backup keeps its current value on restore)
13. **About** - app version, open-source attributions and the full Open Source Licences list, links to the app's licence, source code and privacy policy, map data credit

Your own **Location History** lives in the History tab of the bottom bar. If you hide that tab, a Location History entry appears in this menu instead. Its filter button holds the time-of-day range and the display-only minimum-distance and low-accuracy filters.

Each contact has its own **per-contact settings** screen with the same most-used-first ordering: **Location** (share role, schedule), **Location History**, **Safety & Alerts** (SOS, missed updates, proximity alerts), **Geofences**, **Privacy** (precision, pause, temporary sharing), **Messaging**, **Retention**, and **Security** (supervised mode).

## How It Works

### Identities
Each device generates a unique Nostr keypair on first launch. Your public key is your identity - no email, phone number, or account required. The private key is encrypted with an AES key held in the **Android Keystore** and the ciphertext is persisted via **Jetpack DataStore**.

### Connecting
Share your **Invite QR code** or **Invite Link** (`locapeer://invite?data=<base64>`) found in the profile header at the top of Settings. When a contact scans it, both devices exchange `TRACK_REQUEST` / `TRACK_ACCEPT` events to negotiate initial roles and begin subscribing to each other's encrypted location events.

### Location Events
When sharing is enabled, the app publishes a `HEARTBEAT` event encrypted individually for each subscriber. Heartbeat frequency is motion-adaptive:

| Motion State | Default Interval |
|---|---|
| Vehicle | 1 min |
| Running | 2 min |
| Cycling | 3 min |
| Walking | 5 min |
| Stationary | 15 min |
| Low Battery (<20%) | 30 min |
| Live View (a contact has your pin selected) | 5 sec (15 sec while still or in Battery Saver) |
| SOS active | 15 sec |

Priority, highest first: SOS, then low battery (which also suppresses Live View), then Live View, then motion state. The motion, low-battery and Live View intervals can be changed in Settings (Live View: 5, 10, 15 or 30 s); SOS is fixed. During an SOS, contacts who are not SOS contacts keep getting their regular updates at the regular interval, without the alert.

Motion state is detected by a custom speed-based classifier and corroborated by Android Activity Recognition (sensor-based), so GPS scatter alone can't mislabel a walk as a drive. It is displayed alongside each location ping.

### Trail Between Updates
Each regular update also carries the positions the phone passed since the last one, and both devices add them to the history at the time the person was there. Only positions that show a bend are kept: at least 15 m off the straight line, or further off than their own accuracy radius. Positions less accurate than 50 m, or than the sharing accuracy limit, are left out, and an update carries at most 40.

The trail is history only. It never becomes the current pin and raises no geofence or proximity alert, and the pin still moves once per update (Live View is for watching in real time). A contact who gets the approximate area gets no trail, nor does an SOS alert. A contact with a sharing schedule gets only the part that falls inside it, and one who is added, unpaused or given a temporary share gets nothing from before that. An older app version ignores the trail and shows the updates as before.

### Battery Use
The interval above is how often a location is *sent*. How often the phone *gets* a location is set separately, as rarely as the current state allows:

| State | Location checked |
|---|---|
| Vehicle | every 30 s; up to every 60 s if you chose a vehicle interval over 2 min and Activity Recognition says you are in a vehicle |
| Walking / Running / Cycling | every 60 s with Activity Recognition, otherwise every 30 s |
| Stationary, confirmed still by Activity Recognition (or battery saver on) | every 2 min |
| Stationary, without Activity Recognition | every 30 s for 10 min, every 60 s until 30 min, then every 2 min |
| Low battery | about a third of the low-battery interval, between 2 and 10 min (10 min by default) |
| Live View / SOS | at the live interval / every 10 s |
| Confirming a change of motion (briefly) | every 15 s |

Allowing the **Physical activity** permission therefore saves the most battery; Settings → Location offers it when it is missing. While you move, locations that another app asked for, such as a navigation app, are used too (at most one every 5 s, not on low battery or with Battery Saver on). GPS runs for that app anyway, so this makes the trail finer at no extra GPS cost. A location request that only relaxes accepts a recent fix instead of waking the GPS for a new one. Relays are kept alive by one shared check every 2 minutes (a NIP-01 `REQ` for an event that cannot exist), instead of a ping per relay, and a relay that doesn't answer is reconnected. With the screen off the phone sleeps between locations, and timers stand still, so each location also sends an update that has become due and, at most every 5 minutes, checks the relays. One backstop alarm, at most every 15 minutes, revives the heartbeat service if the system stops it, and the missed-location worker only runs while at least one contact has missed-location alerts on.

### Reading Quality and Retention

Every location attempt is stored once, at ingest, with the reading id, the capture time (UTC plus the device's offset), the receipt time, coordinates, horizontal accuracy, provider, fix age, and an `accepted`/`rejected` status with a reason code (`too_imprecise`, `stale`, `no_fix`, `permission_denied`, `other`). Rejecting a reading never deletes it, and the reject path is logged with its outcome, accuracy and fix age instead of failing silently.

Quality is applied per consumer, never as a capture-time discard. Contacts and live sharing receive accepted readings only; a rejected reading can never enter a sharing payload. Your own history shows all readings, with rejected ones dimmed and kept out of the solid breadcrumb; the "Hide Low-Accuracy Points" setting hides coarse ones, rejected or not. Attempts with no position (location off, permission withdrawn) are never mapped, and a run of them is shown in the list as a single gap line with its reason and attempt count (a run of failed fixes up to 30 minutes long is folded into the stop or trip around it; withdrawn permission never is). Stops and trips are worked out from accepted readings only. Trip/driving detection may use rejected readings but keeps its existing multi-sample hysteresis, so one reading can't flip the mode. The next attempt is scheduled from the last attempt (not the last successful share), with a bounded backoff of at most 2x the cadence, so a run of rejections can't stall collection.

Accepted readings keep the retention policy configured in Settings. Rejected readings are kept for 7 days, then deleted. **Readings are stored even when they are not shared**: "not shared" and "not stored" are different promises. Settings -> Retention -> Clear All Location Data deletes accepted and rejected readings together; no backfill is performed for gaps that predate this behaviour.

### Precision Modes
Each contact relationship can be set to one of two precision levels:

| Mode | Behaviour |
|---|---|
| `EXACT` | Full GPS coordinates transmitted |
| `SUBURB` | Coordinates rounded to 0.01° (a grid of about 1.1 km), obscuring the exact position |

SOS alerts and location sent to a supervisor are always exact.

### Sharing Schedules
Schedule rules specify which days of the week (Monday-Sunday bitmask) and which minutes of the day (`startMinute`-`endMinute`) sharing is active. Multiple rules are combined with OR logic. An empty rule set means always on. SOS alerts bypass schedules entirely. Rules can be set globally or overridden per contact.

### Circles (Group Chats)
Circles are a client-side grouping of contacts you've already added. The creator defines a name and member list; the circle id, name, member list and creator pubkey travel inside a gift-wrapped `ENCRYPTED_DM` (kind 1075) tagged with each recipient's pubkey, so the rest of the circle materialises locally on every member's device without a separate group-invite handshake. There is no shared group key: every member still receives their own individually encrypted copy. A location pin, image or voice note inside a circle uses the same envelope, but the text body is itself a nested media wire envelope (image bytes downscaled and Base64-encoded).

### Temporary Location Sharing
Temporary shares use the same per-peer configuration the regular sharing uses, but add an `endsAt` epoch second that's enforced by a one-shot WorkManager job (`TempShareExpiryWorker`). Starting a temporary share on a contact the user has paused (sharingEnabled = false) is a no-op - the pause is the authoritative gate and must not be silently overwritten.

### Supervised Mode
1. **Registration**: The supervised device sends a `SUPERVISED_REGISTER` event to the supervisor's pubkey. The supervisor receives a persistent notification with **Accept** and **Decline** actions. (A supervisor can also flip the "Supervise" switch on a contact: their device applies the same accept side effects locally and sends a `SUPERVISED_INVITE` the device must accept on its side, so both directions of the handshake need two-sided consent.)
2. **Acceptance**: On accept, the supervisor's device records the relationship (`isMySupervised = true`) and sends `SUPERVISED_REGISTER_ACCEPT` back. The supervised device is notified and supervised mode becomes active. Until then the request shows as pending and settings stay unlocked, so a supervisor who never answers can't lock the device.
3. **Unlock**: When the user needs settings access, a `SUPERVISED_UNLOCK_REQUEST` is sent. The supervisor approves or denies via a real-time notification; the result is reflected on the supervised device within 5 minutes (timeout).
4. **New sharing destinations**: adding a contact is a per-action decision, not a screen unlock. Both doors a supervised device has - scanning someone's invite, and accepting an inbound tracking request after someone scanned theirs - send a `CONTACT_ADD_REQUEST` (kind 1067) naming the proposed contact; only a supervisor approval (kind 1068) performs the add and starts the tracking handshake. Denials leave nothing stored. Each contact-add request can be decided independently. Pending requests survive app restarts and expire six minutes after creation. The supervised device accepts a response only while the request is pending and the response itself is at most five minutes old. Users can leave a circle unless the supervisor owns it or belongs to it. In that case, the app explains why they cannot leave. While under an approved unlock, sharing-relevant changes - pausing peers, precision, roles, SOS contacts, temporary shares, schedules - are batched and reported to the supervisor as a `SETTINGS_CHANGE_SUMMARY` (kind 1069), so "what changed" is always visible.
5. **Lifetime & release**: every state change after establishment is in-band and two-sided. Turning supervised mode off sends a `SUPERVISED_DISABLE_REQUEST` the supervisor must approve or deny (denials keep the gate); the supervisor stopping supervision without deleting the contact sends `SUPERVISED_SUPERVISOR_END`, which unlocks the device and notifies its user. Both sides also fall back to the "detect and notify" guarantee (locked-on missed-heartbeat alerts) for unblockable escapes: the device can't prevent uninstall/force-stop/permission revoke, and "Delete Identity & Erase All Data" sends a best-effort `SUPERVISED_WIPE_NOTICE` before it wipes itself. Approval dialogs are rate-limited so a retrying device can't machine-gun them.

## Nostr Event Kinds

Relays only ever see three kinds from LocaPeer:

| Kind | Name | Purpose |
|---|---|---|
| 1059 | `GIFT_WRAP` | NIP-59 gift wrap around every stored event below |
| 21059 | `EPHEMERAL_GIFT_WRAP` | The same wrap for typing indicators, live-view requests and live-only locations, which relays do not store |
| 22242 | `CLIENT_AUTH` | NIP-42 answer to a relay that asks who is connecting, sent only to that relay and never published |

Inside each wrap is a NIP-59 seal (kind 13) holding one of these:

| Kind | Name | Purpose |
|---|---|---|
| 5 | `EVENT_DELETION` | NIP-09 plaintext deletion request for a published event |
| 1040 | `HEARTBEAT` | Encrypted location ping with motion state, and the positions passed since the last one |
| 1041 | `SOS_ALERT` | High-priority emergency broadcast with coordinates |
| 1042 | `TRACK_REQUEST` | Initiate or change a peer tracking relationship |
| 1043 | `TRACK_ACCEPT` | Accept a tracking request |
| 1044 | `PEER_REMOVED` | Notify peer of contact removal |
| 1045 | `PURGE_REQUEST` | Request deletion of old location data on peer device |
| 1046 | `MESSAGE_PURGE_REQUEST` | Request deletion of old messages on peer device |
| 1047 | `DELIVERY_ACK` | Confirm a single message was delivered |
| 1048 | `READ_RECEIPT` | Confirm one or more messages were read |
| 1049 | `SUPERVISED_UNLOCK_REQUEST` | Supervised device requests settings access |
| 1050 | `SUPERVISED_UNLOCK_RESPONSE` | Supervisor approves or denies access |
| 1051 | `DELETE_MY_MESSAGES` | Request peer delete all messages from this sender |
| 1052 | `DELETE_MY_LOCATION` | Request peer delete all location data from this sender |
| 1053 | `TYPING` | Real-time ephemeral typing indicator |
| 1054 | `TRACK_DECLINE` | Decline a tracking request |
| 1055 | `SUPERVISED_REGISTER` | Supervised device initiates supervisor registration |
| 1056 | `SUPERVISED_REGISTER_ACCEPT` | Supervisor accepts device registration |
| 1057 | `SUPERVISED_REGISTER_DECLINE` | Supervisor declines device registration |
| 1058 | `TRACKING_ALERT` | Notifies peer when someone receives an alert about them |
| 1060 | `LIVE_VIEW_REQUEST` | Request a short-term location update boost |
| 1061 | `SUPERVISED_INVITE` | Supervisor proposes supervising a device (needs device consent) |
| 1062 | `SUPERVISED_INVITE_RESPONSE` | Device answers an invite (declines release the supervisor-side claim) |
| 1063 | `SUPERVISED_SUPERVISOR_END` | Supervisor ends supervision without deleting the contact |
| 1064 | `SUPERVISED_DISABLE_REQUEST` | Supervised device asks to turn supervised mode off |
| 1065 | `SUPERVISED_DISABLE_RESPONSE` | Supervisor approves or denies a disable request |
| 1066 | `SUPERVISED_WIPE_NOTICE` | Best-effort notice that a supervised device erased its identity |
| 1067 | `CONTACT_ADD_REQUEST` | Supervised device asks to approve a NEW sharing contact (by name) |
| 1068 | `CONTACT_ADD_RESPONSE` | Supervisor approves or denies a contact-add request |
| 1069 | `SETTINGS_CHANGE_SUMMARY` | Batched summary of settings changes made under an approved unlock |
| 1070 | `MESSAGE_REACTION` | Emoji reaction to an existing message |
| 1071 | `CIRCLE_DISBAND` | Circle creator removed the circle for every member |
| 1072 | `SHARING_PAUSED` | Location updates to the recipient stopped (or resumed) on purpose |
| 1073 | `MESSAGE_EDIT` | Sender replaced the text of one of their own messages |
| 1074 | `MESSAGE_REPLY` | Links a 1:1 message to the earlier message it quotes |
| 1075 | `ENCRYPTED_DM` | Direct message (text, media or circle envelope) |
| 1076 | `CIRCLE_LEAVE` | Notify circle owner of member departure |
| 1077 | `ARRIVAL` | Sender arrived at or left one of their own areas and chose to tell the recipient (area name and time, no coordinates) |
| 1078 | `SOS_ENDED` | Sender switched their SOS off (time, no coordinates) |

Each application event is addressed to one recipient (`p` tag) and carries its payload as plain JSON content. Before it leaves the device it is gift-wrapped (NIP-59): the event goes out unsigned (the *rumor*), NIP-44 encrypted to the recipient inside a *seal* the sender signs, which is encrypted again inside a *gift wrap* signed by a key made for that one event. The seal is the end-to-end encryption; there is no third layer on the content, which keeps a 150 KB image under a 512 KiB relay event limit after wrapping. Text messages are capped at 216 KiB for the same reason. The wrap carries only the recipient's `p` tag and a NIP-40 `expiration` tag: the heartbeat's own expiry, or 30 days (the catch-up window) for messages, receipts and control events. Seals and stored wraps are dated up to an hour in the past (NIP-17 suggests up to two days; an hour keeps every subscription from replaying two days of location updates), and the receiver checks that the seal's signer is the event's author before accepting it. Kind 5 (`EVENT_DELETION`) uses the NIP-09 layout (an `e` tag naming the message, a plaintext reason) but travels gift-wrapped like the rest, so it only tells the contact's device to delete its copy. Kinds 1075 and 1076 replaced 44 and 1059, which other NIPs use; versions from before gift wrapping cannot exchange events with this one. To make that visible, the app also listens for a few small kinds that only those versions publish unwrapped (heartbeats, SOS, track requests, receipts, typing). When one arrives from a contact, the contact list and their chat say they need to update LocaPeer, until a gift-wrapped event shows they have. From protocol 2 on, every application event also carries a `["lp", "<protocol spoken>", "<oldest protocol read>"]` tag inside the wrap, so relays never see it. A protocol number goes up only when older releases would miss something a release sends. Protocol 3 puts captions inside photo and file messages and otherwise equals protocol 2. Each device keeps the newest declaration from each contact. If a contact's release is too old for ours, the app says they need to update. If ours is too old for theirs, it tells the user to update LocaPeer to reach them. The same record lets a release keep sending an older format to a contact that hasn't updated yet, as captions do. The gift wrap, the seal, the rumor's fields and this tag must stay readable by every later release, so a breaking change goes into kinds and contents.

## Technical Architecture

| Layer | Technology |
|---|---|
| **UI** | Jetpack Compose + Material 3 |
| **Dependency Injection** | Hilt |
| **Storage** | Room (SQLite) + DataStore (Settings & Preferences) |
| **Secure Storage** | Android Keystore + DataStore (AES/GCM) |
| **Networking** | WebSockets via OkHttp |
| **Cryptography** | `secp256k1-kmp` (BIP-340 Schnorr) + Bouncy Castle (NIP-44 v2 ChaCha20-HMAC-SHA256) |
| **Maps** | MapLibre Native (OpenStreetMap raster tiles) |
| **Location** | Google Play services: FusedLocationProviderClient + Activity Recognition |
| **Motion Classification** | Custom GPS speed engine (MotionMath) fused with Activity Recognition (MotionFusion) |
| **Background Work** | WorkManager (retention enforcement, missed-location alerts while any are enabled, temporary-share expiry), a self-rearming backstop alarm that revives the heartbeat service, + boot receiver |
| **Licences** | AboutLibraries Gradle plugin (licence list generated per build variant) |
| **QR Codes** | ZXing core for generation and decoding, with CameraX supplying the scanner frames |
| **Localization** | AppCompat per-app locales (`AppCompatDelegate.setApplicationLocales`) |

## Building

**Requirements**
- Android Studio (latest stable recommended, for `compileSdk` 37.2 support)
- JDK 25+ (the build compiles to Java 21 bytecode)
- Android SDK: `compileSdk` 37.2, `targetSdk` 37, `minSdk` 26 (Android 8.0)

```bash
git clone https://github.com/daygle/LocaPeer.git
cd LocaPeer
./gradlew assembleDebug
```

### Signed release AAB (GitHub Actions)

Signed release builds run on CI (`.github/workflows/android-release.yml`), so the Android Studio
*Generate Signed Bundle* wizard is no longer needed. To release `main`, open **Actions -> Android
Release -> Run workflow** and press the button. It takes the next patch version after the latest tag
(1.1.106 -> 1.1.107), and creates the tag and the GitHub Release once the bundle is built, so a failed
run leaves nothing behind. Untick *Publish the release* to only build the bundle.

A release needs its notes in `play-store/en-AU/release-notes/<version>.txt` on `main` and stops at the
start without them (see `play-store/README.md`). They go at the top of the GitHub Release.

To choose the version yourself, push a tag instead:

```bash
git tag v1.1.99
git push origin v1.1.99
```

No file needs editing for a release: `v1.1.99` gives `versionName` 1.1.99 and `versionCode` 1001099
(major x 1000000 + minor x 1000 + patch; minor and patch must stay below 1000, or the build fails).
Local builds take the version of the latest tag in your clone (`git fetch --tags` brings it up to
date), or 0.0.1 without tags; `-PappVersionName=1.2.3` overrides it.

The workflow runs lint (`lintRelease`, with `warningsAsErrors` on) and the unit tests first, so any
lint warning or failing test stops the release before anything is signed or published. It then builds a signed AAB for Google Play,
named `LocaPeer-<version>.aab`, attaches it to a GitHub Release and uploads it as a workflow
artifact on its own, not wrapped in a zip. No APK is built. R8's `mapping.txt` is uploaded as the
separate `LocaPeer-mapping` artifact; upload it in Play Console alongside the bundle so crash traces
are deobfuscated.

Add your signing key to **Settings -> Secrets and variables -> Actions** - use the *same keystore*
you have been signing with, so Play keeps recognising it as your upload key:

| Secret | Value |
| --- | --- |
| `KEYSTORE_BASE64` | the keystore file, base64-encoded (command below) |
| `KEYSTORE_PASSWORD` | keystore password |
| `KEY_ALIAS` | key alias |
| `KEY_PASSWORD` | key password |

```bash
# Linux/macOS; paste the single-line output as KEYSTORE_BASE64
base64 -w0 ~/keystores/locapeer-release.jks
```

Local builds are unaffected: without those values `assembleRelease` just produces an unsigned APK,
and the Android Studio wizard still signs with the keystore you select. To sign from the command
line instead, pass the same values as Gradle properties:

```bash
./gradlew assembleRelease \
  -PlocapeerKeystoreFile=/path/to/release.jks \
  -PlocapeerKeystorePassword=*** -PlocapeerKeyAlias=*** -PlocapeerKeyPassword=***
```

**Public relays**: `wss://relay.daygle.net`, `wss://nos.lol`, `wss://relay.damus.io`, `wss://relay.snort.social`

## Permissions

| Permission | Why |
|---|---|
| Location (precise, approximate, all the time) | Share your location, including in the background |
| Physical activity | Activity Recognition: tells still from moving, so location is checked less often (optional, saves battery) |
| Notifications | Messages, alerts, SOS and the sharing notification |
| Camera | Scan invite QR codes |
| Microphone | Record voice notes |
| Alarms & reminders (exact alarms) | The backstop alarm that keeps sharing running in Doze |
| Ignore battery optimisations (asked during setup; also in Settings → Security → Permissions) | Keep sharing reliable on phones that stop background apps |
| Biometrics | Application lock |
| Google Play billing | Optional tips on the Support screen |
| Foreground service, wake lock, start at boot, network | Run location sharing in the background and resume it after a restart |

The map shows a warning, one at a time, while the location permission is missing, device location is off, background location or notifications are not allowed, geofence or proximity alerts are on while location sharing is off (Android can then stop the app in the background, which delays them), or battery optimisation is on. The last four can be dismissed for a week, or for good with "Don't Remind Again"; Settings → Security → Permissions always shows what is missing. The two about location permissions show only while sharing is on.

## Privacy & Security

- **Zero Trust Relay**: The Nostr relay is a dumb transport. Every event is NIP-59 gift-wrapped (two NIP-44 v2 layers), so a relay sees only the recipient's public key, a one-time sender key, a time blurred by up to an hour, the size, and the `expiration` tag. It cannot read your location or messages, tell which contact sent an event, or tell a location update from a message. It still sees when an event arrives and from which network address.
- **Peer-Peer Encryption**: Each heartbeat is encrypted individually for its recipient using keys derived for that conversation.
- **Keystore-Protected Identity**: The private key is stored wrapped by an Android Keystore AES key (hardware-backed where supported). Signing/decryption uses the unwrapped key in app memory. An explicit identity backup exports it, so protect backup files with a password.
- **Schnorr Signatures**: The gift wrap and the seal inside it are signed with BIP-340 Schnorr, and recipients verify both before processing. The application event inside is never signed (NIP-59): the seal's signature proves who sent it to the recipient, while a leaked copy of the event alone proves nothing.
- **Tracking Transparency**: `TRACKING_ALERT` (kind 1058) events notify you if another user receives a geofence or proximity alert triggered by your movement, ensuring you are aware of how your location data is being monitored.
- **Sender-Side Quality Gate**: Optionally refuse to *share* your own fixes coarser than a chosen accuracy, so a stray cell-tower fix never paints a misleading pin (SOS is never gated). The rejected reading is still stored locally, marked with its reason and quality, so the owner can see why their shared trail has a hole; it is never sent to a contact. A separate history-only accuracy filter hides - without deleting - low-quality pings from the displayed trail. Stored readings, including ones that were never shared, are clearable from Settings -> Retention.
- **Encrypted Local Storage**: Contacts, location history and messages are stored in a SQLCipher-encrypted database inside the app sandbox. Its random 256-bit key is wrapped by an Android Keystore key and never leaves the device; a database from an earlier version is encrypted in place on first launch. If the Keystore key is ever lost, the local database can't be decrypted and the app starts empty (the identity key depends on the same Keystore). The key is available whenever the app runs, so this protects data at rest (e.g. a copied file or a forensic image), not a running, unlocked app; application lock remains a UI gate. System backup/transfer excludes app data; explicit backups are user-controlled.
- **Encrypted Backups**: Backup files can be password-protected; the payload is AES-256-GCM encrypted under a PBKDF2-HMAC-SHA256 key (600,000 iterations).
- **Bidirectional Deletion**: Long-press a message to delete it locally, on the recipient's device via NIP-09 `EVENT_DELETION` (kind 5) - one event per fan-out copy for circle messages, exactly the `e` tag the recipient's matcher expects - or both at once. Bulk delete works the same way from the conversation and contacts screens.
- **Deletion Honesty**: Bulk "mark read / mark unread" on the conversation list never sends read receipts or NIP-09 deletion events to the sender; only opening the chat and explicitly removing content does.
- **On-Device Geocoding Opt-In**: All geocoding is off by default and gated behind a single "Look Up Addresses" opt-in, because it queries the OS geocoder off-device. That covers reverse geocoding (street addresses in History and on map pins, which sends tracked coordinates) and address search in the geofence editor (which sends only the text you type, when you explicitly run a search).
- **Bounded Relay Retention**: Every stored gift wrap carries a NIP-40 `expiration`, so relays that honour NIP-40 drop it: 7 days for regular heartbeats and SOS fixes (their catch-up window), and 30 days for messages, receipts and control events (theirs). Live-only pulses go out in ephemeral wraps, which relays do not store at all. A device offline for longer than that could not fetch them anyway. NIP-44 has no forward secrecy, so this limits what a private key leaked later could decrypt from relay storage. Relays that ignore NIP-40 may keep events longer.
- **Replay Protection**: Control events are checked for freshness (300-second window for unlock events, 24-hour window for registration); after being offline, the app catches up on up to 30 days of control events and messages (with their delivery/read receipts) and 7 days of location heartbeats, in one catch-up of gift wraps paged back 1,000 at a time. Each limit is applied once a wrap is open, since relays can no longer tell the kinds apart.
- **Outbox Reliability**: Failed socket sends (e.g. transient disconnect) are parked in a per-relay pending-message table and retried with exponential backoff (5 s → 10 s → ... capped at 5 min). A queued event stays queued until the relay answers `OK` (NIP-01): if the socket drops before the answer, it is resent on the next connection, and a live send that never got an answer is moved into the queue. A relay that rejects an event as `duplicate`, `invalid`, `blocked`, `pow` or `restricted` settles it for good; other rejections (e.g. `rate-limited`) are retried. Relays that never send `OK` are covered by a 30-second timeout, after which the event is assumed delivered so the queue can't grow forever. This way an event travelling across two flaky relays doesn't lose a copy just because one was down at sec 0. Regular location heartbeats recorded without a connection are queued too, so contacts get the missing part of the trail once the sender is back online: up to 300 per relay (the newest, all contacts together) from the last 24 hours. Receivers store positions older than 10 minutes as history and raise no area or proximity alerts for them. An event that was held back like this is wrapped with a date after its own, so a device that restarted in the meantime takes it as new and not as an old one replayed by the relay. Queued SOS alerts go out before everything else, the newest first; up to 600 per relay are kept for 24 hours. Anything else still queued after 30 days, as far back as a device catches up, is dropped, so a relay that never returns cannot collect messages and photos without end. Ephemeral signals (typing indicators, live-view requests) are never queued, since they are meaningless once the moment has passed.
- **Reconnect Without Replay**: Each relay remembers up to when it had delivered everything on the live subscription, so a reconnect (a network handover, a relay restart) asks only from there, less the one-hour gift-wrap backdating and five minutes for clock skew, instead of from when the app started. Progress stops at any event that had to be dropped, so that event is asked for again.
- **Relays Per Contact**: An event goes to your own enabled relays and the recipient's, not to relays that are connected only for other contacts, so one contact's relay is not told who else you are in touch with. If the recipient's relay is unknown or not connected because of the 32-relay limit, it goes to every relay instead, so a shared one can still deliver it.
- **Cross-Relay Suppression Defense**: Gift wraps already opened are remembered (up to 4,000), so copies from other relays are skipped without decrypting them again. Recent event IDs are cached only AFTER their Schnorr signature verifies (and an opened event's ID is computed on the device, never taken from the sender), so a forged-event attack can't poison the cache and silence a genuine event that arrives later. The recent-ID cache keeps a separate window of up to 500 IDs per sender (2,000 in total), so one peer flooding events can only push out its own entries; it is persisted in DataStore every 100 events.
- **Application Lock**: Optional biometric or device-credential prompt at launch, with a user-chosen re-lock grace period. Whole-process backgrounding (via `ProcessLifecycleOwner`) - not per-Activity stop - controls re-lock, so a transient system permission dialog doesn't sign you out mid-task. No static PIN to compromise; the device's own biometrics are the only keys. On Android 11+ the unlock is bound to a per-use Android Keystore key: the app opens only after that key has actually been used, so a spoofed "success" callback isn't enough. Android 8–10 can't bind a device PIN to a key, so there the system prompt's result is trusted.
- **UI Hardening**: `FLAG_SECURE` prevents screenshots and screen recordings across the whole app, and the private-key reveal screen warns the user to treat the key like a password.
- **Tips Without Tracking**: Tips go through the Google Play Billing Library, which contacts Google Play and sends Google its own diagnostics while it is in use. The app connects to it only while the Support screen is open, or while a tip given on this phone still has to be finished. LocaPeer receives no card or identity details and sends nothing about a tip anywhere else.
- **Open Attributions**: The About screen highlights the main open-source libraries (MapLibre, OkHttp, Jetpack Compose, Hilt, Room, SQLCipher, Bouncy Castle, secp256k1, ZXing), credits OpenStreetMap contributors for map data, and links to LocaPeer's MIT licence, source code and [privacy policy](https://daygle.net/privacy-policy.php#locapeer). **Open Source Licences** lists every open-source component the app ships with and its full licence text, generated at build time by [AboutLibraries](https://github.com/mikepenz/AboutLibraries) from the dependencies of the build.

## License

This project is licensed under the MIT License. See the [LICENSE](LICENSE) file for details.
