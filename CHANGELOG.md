# Changelog

## Unreleased

- D-pad scrolling up in the inbox no longer jumps to the toolbar mid-list; sideways navigation from the inbox list reaches the toolbar buttons.
- Selecting a search result opens and focuses that exact message, including older history, and conversations now have their own Search button for finding messages inside the thread.
- Contact suggestions and names ignore number formatting, so typing a saved number without dashes still matches the contact, and inbox names stay consistent.
- Short-press picture messages to open the image full screen, and short-press long text messages to view the full text.
- New "Asterisk key goes back" setting lets you disable * acting as Back.
- Back from a conversation opened from a notification returns to the inbox instead of exiting the app.

## 0.5.26

- D-pad navigation no longer gets stuck at the top of a conversation. At the oldest message, Up stays there and Down moves back through the chat normally, and pressing Down from the toolbar lands on the first visible message instead of jumping to the newest one.
- Search now finds words in older messages, not just conversation names and the latest preview. Matching conversations show the older message's text and date, and the search runs against the phone's message database without loading the whole chat history.

## 0.5.25

This update is mostly about reliability: fewer messages lost, duplicated, or sent to the wrong place.

- Incoming texts and picture messages are saved more carefully. If the phone is busy or processing has to retry, a message should no longer disappear, show up twice, or alert you twice.
- A long text is now only marked as sent once all of its pieces have gone through. If one piece fails, you’ll see that instead of a misleading success.
- Drafts are safer. Leaving a thread quickly won’t lose what you typed, an old draft loading late won’t overwrite your typing or your chosen SIM, and a confirmed send won’t be cancelled just because you left the thread.
- The inbox no longer stays blank if you say no to notifications, photos, contacts, or phone details. Only text-message access is essential to load your conversations, and if that is missing you’ll see a clear message with a way to retry.
- Opening a conversation from a notification or a link now lands in the right place with the right people. Switching from one conversation to another won’t carry a draft, photo, or scheduled time into the wrong chat.
- In long chats with a mix of texts and picture messages, older messages load without skipping any, and the history you’ve already scrolled through stays put when you leave and come back.
- Replying straight from a notification now goes to everyone in the conversation, on the SIM the message arrived on. If the reply can’t be sent, it’s saved as a draft instead of vanishing while the thread is marked read.
- Picture-message downloads are safer when they fail: you can retry them, and the “waiting to download” notification clears away properly afterwards instead of sticking around.
- On Kyocera flip phones, cover-screen alerts now follow your current lock-screen privacy setting and disappear when you dismiss the notification, instead of resurfacing later. The preview alert also clears itself.
- Messages restored from the Recycle Bin keep the SIM they belonged to, and backups are less likely to be damaged if something interrupts them. Restoring a backup brings settings, lists, and scheduled-message alarms back more completely.
- Settings → Notifications now opens correctly on older Android phones instead of closing the app.
- dumber.chat is steadier: reconnecting after verifying again no longer kicks the new session out, messages arriving while things are syncing are less likely to be dropped, a phone clock that’s off won’t hide new encrypted messages, damaged account data won’t take down regular texting, and encrypted replies won’t quietly turn into plain texts on the wrong SIM.
- Downloaded app updates are checked to be signed by the same key as the app you already have before you’re asked to install them.

## 0.5.24

- Messages containing links or phone numbers are fully navigable again: the context menu, bubble focus highlight and long-press work, and long messages scroll line by line past hyperlinks.
- Long SMS texts are sent as multipart SMS instead of being converted to MMS, and multipart sent/delivery status waits for every part.
- Failed messages retry with a tap/OK. Hardware Enter honours the Send-on-enter setting.
- Scheduled messages missed while the phone was off now send late instead of being marked failed, and restored backups re-arm their alarms.
- Backup restore now replaces muted/pinned/archived sets and restores the full settings set, theme and contact colors.
- Conversation renames now persist and show in the conversation list.
- Drafts are no longer lost when leaving a thread, overwritten by a late restore, or clobbered by forwarding; camera attachments are stored outside the cache.
- Notification replies use the SIM they arrived on; direct replies no longer crash when dumber.chat has no usable SIM.
- MMS: messages are kept when attachment lookup temporarily fails, duplicate notifications are suppressed, empty carrier receipts stay hidden, and failed downloads surface a Download action.
- dumber.chat: incoming messages are stored durably before any other step, messages sent while disconnected arrive on reconnect, stale client sessions refresh after re-verification, group creation can be discarded, and the availability recheck is reachable when needed.
- Updates: experimental opt-out works from experimental builds, downloaded APKs are checked against the installed signing key, and the updater sees experimental assets beyond the first 100.
- The database downgrade path no longer bricks the app, and the historical 3→4 migration now creates the correct table.
- Long messages scroll line by line with Up/Down on the D-pad. A hyperlink becomes selectable when it scrolls into view, and scrolling continues past it to the end of the message.

## 0.5.23

- Long messages can be read in full from the message menu: hold OK on the message and choose **View full message**. The dialog scrolls with the D-pad.
- Empty-MMS cleanup is safer: a real MMS is no longer deleted when the provider fails to return its parts.

## 0.5.22

- The closed-phone messaging screen now uses the same section rows as Settings: four focusable rows show each status and open its setting. The tips section was removed.

## 0.5.21

- Long conversations keep the history you have already scrolled through. Returning from the inbox shows it instantly and refreshes only the newest messages, instead of resetting to the first page.
- Older history starts loading a little earlier while scrolling up.
- The closed-phone messaging screen now has a clearer status card, grouped setup actions and a tips section.

## 0.5.20

- Fix incoming SMS/MMS crashing on Android 10–13. The background receive workers were passing Android 14's remote-messaging foreground-service type on older versions, where it is not allowed.

## 0.5.19

- D-pad navigation through a conversation now works past messages containing links. Links are still tappable and OK still opens them, but arrow keys no longer get swallowed by the link handler.
- Sent picture/audio MMS messages now refresh from the provider instead of leaving a stale "MMS" placeholder when parts are attached a moment later.
- Tapping an incoming MMS bubble that has not downloaded yet starts the download. Empty carrier receipts or notices are hidden when there is nothing to download, and after a completed download leaves no content.

## 0.5.18

- Adds Kyocera cover-screen alerts on supported DuraXV models, so messages can be seen with the flip closed.
- Adds a Closed-phone messaging settings screen with default-app, battery, notification, and cover-screen checks.
- Improves lock-screen notifications and adds shortcuts to the relevant Android settings.
- Includes guidance for Kyocera Eco Mode, firmware updates, and exiting apps with CLR/Back.

## 0.5.17.1

- Fixes a crash and lost messages when receiving texts on older Kyocera phones.
- Makes receiving texts and picture messages more reliable.
- Adds a safe fallback if Android cannot queue message processing in the background.
- Moves dumber.chat to its new server. Existing encrypted messaging users need to verify their phone number again to reconnect.

## 0.5.17

- The inbox opens faster and keeps showing contact names when you return from a chat.
- Very long chats load faster.
- New messages now appear right away in an open chat, including on Kyocera phones.
- Text and picture messages are more likely to arrive while the phone is closed.
- Search now has an OK button you can select with the D-pad.
- The selected message is easier to see, text is easier to read in light and dark themes, and pressing Up from the message box goes straight to the top buttons.

## 0.5.16

- Pressing the center/OK key in the message box now sends the message when there is text or an attachment, instead of inserting a new line. While a T9/TT9 keyboard is composing or selecting a word, the center key still belongs to the keyboard. Enter still inserts a newline.

## 0.5.15

- Reactions from iPhones and Google Messages (for example **Liked “See you at 5”** or **👍 to “See you at 5”**) now appear as a reaction on the original message instead of as a separate text. Hold OK on a message and choose **View reactions** to see who reacted. Turn this off under Settings → **Show Reactions on Messages** to see the original texts.
- React to a received message: hold OK on it, choose **React** and pick an emoji. **Remove my reaction** takes it back. Reactions are sent as a normal text in the Google Messages format.

## 0.5.14

- Adds optional encrypted group chat through dumber.chat. Create a group, invite registered contacts, and accept or decline invitations. Admins can rename, invite, remove and appoint admins; members can leave. Group messages are end-to-end encrypted and never fall back to SMS/MMS.
- Includes the direct encrypted messaging improvements from the dumber.chat line, with availability checks and retry controls.
- Existing experimental dumber.chat installs can update to this release without losing data: both earlier database layouts are upgraded to the current one.
- Regular SMS/MMS, including carrier group messaging, is unchanged when dumber.chat is not connected.

## 0.5.13

- The photo attachment option is now simply called **Photo**. Audio remains a separate menu option.

## 0.5.12

- Sending a photo now opens a built-in photo grid, so it works even when the phone's file picker shows empty folders. A "Browse files" button is available as a fallback.
- The attach menu now has separate **Photo from gallery** and **Audio** options. Audio opens an audio-only file picker.

## 0.5.11

- European date format now uses dots, for example 31.12.27 instead of 31/12/27. Choose it under Settings → Date Format.

## 0.5.10

- When "Use Recycle Bin" is off, the conversation and message menus now say **Delete**, matching what actually happens.
- The app can now be translated by the community. If a translation exists for your phone's language, the app uses it automatically. See `TRANSLATING.md` to help.
- Includes complete German and Spanish translations. The app follows your phone's language automatically.

## 0.5.9.1

- Fixes a crash for anyone who installed an experimental build that used a newer message database layout. The app can read the newer layout again and keeps existing messages and app data.
- This update is only needed if the app closes immediately after opening; it does not change normal messaging behavior.

## 0.5.9

- Reply directly to a message from its notification, without opening the app. Watches and companion apps that support notification actions can offer Reply, voice replies and canned replies.
- Checking for updates now shows download progress, so a slow or failed download is visible instead of appearing to hang.
- If a message cannot be sent, the text is put back in the message box and the error is shown, so it is not lost.
- Release builds are verified against the expected signing certificate before publishing.

## 0.5.8

- Read status and message counts refresh more reliably when you open or read a conversation, including when a new message arrives while it is open.
- Contact names can still load when a device's Contacts app does not support photo lookups.
- D-pad users can move from the conversation name field to Save when renaming.
- Search stays filtered when the conversation list refreshes.
- Failed retries no longer remove the original failed message unless a replacement send starts. Scheduled-send failures are recorded more reliably.
- Recycle Bin keeps conversations and MMS attachments available until you permanently delete them. Restored SMS keeps its direction, thread and read state.
- Saving attachments will not overwrite files with the same name, and sharing one attachment will not interrupt another share.

## 0.5.7

- Conversations appear before contact names finish loading, so you can open messages sooner.
- New message updates no longer keep restarting the conversation list while it loads.
- Incoming texts update the message list before contact lookups and notification work finish.

Reports of missed or delayed messages are still being investigated. This update improves how messages appear in the app; it does not confirm a fix for every delivery problem.

## 0.5.6

- New messages can appear as a banner with the sender and message preview. Choose a quieter notification style in Settings if you prefer.
- Choose one long buzz or two short buzzes for new message alerts.
- D-pad navigation moves through messages with Up and Down. From the message box, Up returns to the newest message; Left and Right reach the top buttons.
- Amber focus highlighting is easier to see in both light and dark themes, including menus.
- Dark theme now uses a black background to save power on AMOLED screens.
