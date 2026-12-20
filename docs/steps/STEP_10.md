# Step 10 — Presence, notifications and settings

[Project](../../README.md) · [Index](../README.md) · [Previous](STEP_09.md) · [Next](STEP_11.md)

## Check three independent accounts

Sign in with three accounts in one window. Give each a different combination of sound, pop-up, preview and font preferences. Change one status and mute one chat. Verify that the others retain their settings. The server stores `user_settings` and `notification_settings` per account so they follow the user to another computer.

| Control | Behaviour |
|---|---|
| Presence | Choose Online, Away, Busy, Do not disturb or Invisible. The connection badge independently says Connected or Disconnected. |
| Status message | Up to 140 characters with a visible character. Expiry options include 30 minutes, one or four hours, today, a week and no expiry. |
| Automatic Away | Window inactivity can change Online to Away. New input restores an automatically selected Away. Explicit choices survive late timer updates. |
| Contacts | A coloured dot and detail text show authorised presence, status or last seen. |
| Unread counts | Conversation counts survive sign-in. Muted chats do not contribute to the account badge. |
| Mute | Right-click a conversation. Choose 15 minutes, 1, 8 or 24 hours, a week, a custom duration or indefinite mute. Enabled mentions can break through a chat mute. |
| Notifications | Open the saved list to mark notifications read. A foreground window uses an in-app toast. Windows can display a tray notification in the background. |
| Settings | Enable a category, choose pop-up and sound, control previews, quiet hours, Away delay and font size. |

## Presence and heartbeat

`user_presence.state` tracks current presence. `preferred_state` survives logout. `manual` distinguishes a deliberate choice from the timer. The server accepts automatic Away only from Online and automatic Online only from automatic Away.

Only eligible contacts and private-chat partners receive updates, subject to visibility and blocks. Losing access produces Offline without a last-seen timestamp. Regaining access refreshes the state. Invisible appears Offline to others and avoids advancing last seen while invisible. A change targets up to 500 related users.

In protocol 2, `HELLO_OK` announces `heartbeatTimeoutMs=45000`. Every inbound client frame counts. `ChatService` sends `PING` after 15 seconds of outbound silence. Ten seconds without the PING reply closes the client connection. The server closes a silent connection after 45 seconds. A client receiving events still needs to send frames. This distinction mattered during [mixed traffic](STEP_12.md). Protocol 1 remains compatible with the original console.

## Notification rules

1. The server applies per-type settings. Disabled types create no entry. If mention alerts are disabled, the ordinary message policy applies.
2. Chat mute suppresses sound and pop-ups except for eligible mentions. Do Not Disturb suppresses both channels. Enabled durable events can still appear in the centre.
3. Only `MENTION`, `CONTACT_REQUEST`, `CALL_INVITE` and `GROUP_CHANGE` persist. Ordinary messages already have history. Online and offline events are transient. Call invitations use the call UI without a separate Settings toggle.
4. With `showPreview=false` the server omits message text from notification events. A saved mention in the app can still display text. A 120-character preview avoids splitting UTF-16 surrogate pairs.
5. Deleting a message also removes related alerts. Hiding or clearing removes them only for the requesting account. The client refreshes counts.
6. Quiet hours follow the client clock. Windows notifications use an AWT `TrayIcon` created on demand and removed on exit. The system can identify Java as their source. Two generated PCM tones, A5 and E6, are rate limited to one alert per 1.2 seconds.

## Protocol, workers and storage

[Protocol fields](../PROTOCOL.md#presence-and-notifications) cover `PRESENCE_LIST`, `PRESENCE_SET`, `STATUS_SET`, `STATUS_CLEAR`, `SETTINGS_GET`, `SETTINGS_SET`, `NOTIFICATIONS`, `NOTIFICATIONS_READ`, `CHAT_MUTE` and `CHAT_UNMUTE`. The server pushes `PRESENCE` and `NOTIFICATION` events.

| Worker | Responsibility |
|---|---|
| `chat-selector` | Records frames and checks liveness roughly once a second |
| `store-writer` | Commits presence, settings and notification updates before publishing |
| `presence-sweeper` | Every 30 seconds expires status text, reconciles disconnected users and deletes read notifications older than 30 days |
| `chat-timer-*` | Checks whether to ping at one third of the heartbeat interval |
| JavaFX `Timeline` | Every ten seconds updates window inactivity and expired mutes |
| AWT and `notification-sound` | Handle desktop alerts and audio outside the UI thread |

**Run one server per database.** The sweeper decides who is online using that server's live sessions. Window inactivity is local to the app. Quiet hours can differ across devices.

V7 adds `user_presence.preferred_state` and `user_settings`. Away delay ranges from 0 to 240 minutes, font size from 11 to 20, and quiet times must be distinct and supplied together or both absent. A descending user notification index and partial status expiry index support lookups. The code reuses `user_status_messages`, `notifications`, `notification_settings` and `chat_settings.muted_until`.

On the server, follow `PresenceRepository`, `NotificationRepository`, `PresenceService`, `Room` and `ConversationRepository`. Shared models include `Presence`, `Notification` and `AccountSettings`. JavaFX uses `AccountDialogs`, `Alerts`, `DesktopNotifier`, `NotificationSound` and `FontScale`. Font scaling applies a second in-memory stylesheet while preserving theme proportions. Login failures return to the form with the name, reason and Caps Lock hint. A failed new name stays out of the account list.

## Acceptance record

`PresenceDemo` in `presence-notification-checks` passed 237 assertions across p01–p18 on 13 December 2026. Use the [test database instructions](../TESTING.md).

| ID | Behaviour checked |
|---|---|
| p01 | HELLO timeout, initial self presence and an empty contacts list |
| p02 | Saved contact request, acceptance and stranger isolation |
| p03 | Busy status, expiry sweep and invalid values |
| p04 | Automatic Away respects explicit choices |
| p05 | Invisible appears Offline, returning produces the default silent visual contact alert |
| p06 | Switching privacy from NOBODY to CONTACTS updates presence immediately |
| p07–p08 | Three accounts retain independent settings and notification output, invalid settings leave them intact |
| p09 | Disabling an alert still allows message delivery |
| p10 | Account-specific mute, mention exception, duration, cancellation, permissions and validation |
| p11 | Do Not Disturb keeps saved mentions silent |
| p12 | Unread count falls after a read receipt |
| p13 | List and mark only owned entries, no storage for disabled types |
| p14 | Group changes generate the corresponding event |
| p15 | Logout, last seen and preferred presence on return |
| p16 | Silent session expires while the heartbeat client stays connected |
| p17 | Emoji boundary, deleted mentions, disabled mention fallback and invisible-only status rejection |
| p18 | 105 saved entries paged as 100 plus 5, strict order, no duplicates and total unread |

For manual checks, minimise the app and click a Windows alert, test quiet hours, mute exceptions, DND, Invisible, Away after five minutes, expiry, the saved list and unread counts after login. Custom mute, shortened-name tooltips, counters and adaptive text were accepted locally. The separate above-history-limit UI case lacked manual confirmation. Group avatars use `GROUP_PHOTO_CHANGED`. Reconnect feedback is kept separate from chat messages.

[Acceptance report](../FINAL_ACCEPTANCE_1_10.md)
