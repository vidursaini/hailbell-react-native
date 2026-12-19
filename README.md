# Hailbell React Native SDK

In-app support chat and push for React Native and Expo apps on iOS 16+ and Android 7+. It wraps the native SDKs: the chat is the same SwiftUI and Compose screen that native apps show, and every call goes to the native call of the same name.

When the support AI hands a chat to your team while nobody is around, the chat shows a reply time card saying when to expect a reply, in the customer's own time, with a button to turn on notifications. The card arrived in 1.1.2; earlier versions show the same words as a normal message.

The step-by-step setup is in [GUIDE.md](GUIDE.md), covering the config plugin, push with expo-notifications or React Native Firebase, offers and store review. This page is the API reference.

```ts
import { Hailbell, HailbellPush, useHailbellUnread } from '@hailbell/react-native';

Hailbell.configure({ appId: 'app_...' });
Hailbell.open();
```

## Hailbell

| API | Use |
| --- | --- |
| `Hailbell.configure({ appId, baseUrl? })` | Call once at launch. With the config plugin's `appId`, the native side configures before JS runs and this does nothing. |
| `Hailbell.open()` / `Hailbell.close()` | Shows the native chat as a full-height sheet / closes it. With Requests on, `open` shows the screen the dashboard puts first. `open` never stacks a second chat. |
| `Hailbell.open({ surface })` | 1.4.0. Opens one screen directly: `'requests'` for the board, `'chat'` for the chat. |
| `Hailbell.identify({ userId, name, email, identityToken })` | Who the user is. Only `identityToken`, an HS256 JWT signed with the app's identity secret, links the chat across devices. |
| `Hailbell.identify({ name, email, firebaseIdToken })` | For Firebase Auth: `firebaseIdToken` returns the current ID token (or a promise of it). Hailbell calls it for every session. |
| `Hailbell.setMetadata(record)` | Context beside the chat, merged with earlier values. Numbers and booleans are sent as text; `null` is left out. |
| `Hailbell.track(event, properties?)` | A signal such as `paywall_decline` or `chat_opened`. |
| `Hailbell.setPaywallPlacements(list)` | The placements an offer can open. |
| `Hailbell.onPaywall = (placement, purchased) => {}` | Open the paywall, and call `purchased()` if they buy. `null` turns offers off. |
| `Hailbell.setPushToken(token, { sandbox? })` | The APNs token on iOS, the FCM token on Android. Takes a string or expo-notifications' `DevicePushToken`. Rejects Expo push tokens. |
| `Hailbell.handleNotification(payload): boolean` | For a tapped notification from any push library. Opens the chat for a reply, the Requests board on the request for a push about one, or a campaign's link (or hands it to `HailbellPush.onOpen`). False for other notifications. |
| `Hailbell.unreadCount` | Replies not yet read. |
| `Hailbell.addUnreadCountListener(fn)` | Calls `fn(count)` on changes; returns `{ remove() }`. |
| `useHailbellUnread()` | The unread count as a React hook, for a badge. |
| `Hailbell.shakeToReport` | Default false. When true, shaking the phone opens the bug report screen. |
| `Hailbell.trackScreen(name)` | Notes the screen the user is on. A bug report carries the last 10. |
| `Hailbell.reportBug()` | Opens the bug report screen, for a "Report a problem" button. |
| `Hailbell.log(line)` | 1.1.0. Keeps a line for the next bug report. The last 50 stay in memory on the phone. |
| `Hailbell.logRequest(method, url, status)` | 1.1.0. Records a failed request (status 400 or more, or no answer). A bug report carries the last 10: method, address, status and time, never bodies or headers. |
| `Hailbell.setProfile({ name, photoUrl })` | 1.7.0. The user's public name and picture, for a Requests board set to *Names and pictures from your app*. See [Usernames and profile pictures](#usernames-and-profile-pictures-170). |
| `Hailbell.reset()` | On sign-out: clears the identity, the public profile and the cached chat. |
| `await Hailbell.deleteData()` | Deletes the user's chat, images and details from Hailbell. Rejects if the server can't be reached. |
| `Hailbell.teamPhoto` | Deprecated: set the photo in the dashboard. A bundled photo shows only until the chat hears from Hailbell, and never once the dashboard signs replies as the team, turns photos off or sets a photo for this app. |
| `Hailbell.darkMode` | `true` or `false` fixes the look of Hailbell's screens. `null` (default): from 1.6.0 the dashboard's chat design decides when it says Always light or Always dark, otherwise the native screen that opens Hailbell. |
| `Hailbell.asksForNotifications` | Default true. Set false if your app asks for notification permission itself. |
| `Hailbell.push` | The same object as `HailbellPush`. |

## Requests

**Optional moderation.** When configured, each public post, comment or reply asks whether to share its text (including any personal details) with the named service. The author can request team review or cancel. Older clients go to manual review on moderated boards. Private chat is excluded. No provider key goes in your app. [Set up moderation](https://hailbell.com/docs#request-moderation).

From 1.4.0 your app can have a Requests board: a public list where users post feature requests, upvote them and comment, and your team answers with a Team badge and moves each request through a status. It is the native screen from the iOS and Android SDKs (1.7.0), like the chat.

You turn it on in the Hailbell dashboard, per app, and pick which screen opens first: the board (with a button to the chat), the chat (with a button to the board), or the board only. `Hailbell.open()` follows that choice, so an app that already calls `open()` gets the board without a code change once it ships with 1.4.0. A chat-only app needs no change either: `open()` keeps showing the chat as a sheet.

To open one screen whatever the dashboard puts first:

```ts
Hailbell.open({ surface: 'requests' });   // the board
Hailbell.open({ surface: 'chat' });       // the chat
```

If the dashboard has that screen off, the one that is on opens instead. A tapped reply notification always opens the chat, and `Hailbell.close()` closes the Requests screen too.

A tapped push about a request (your team commented or changed its status, someone replied, a request the user voted for was completed) opens the board on that request, on iOS and Android, from 1.5.0 (native SDK 1.8.0). The package does it for the notifications it handles (its notification delegate on iOS, the SDK's own notification on Android), and so does `Hailbell.handleNotification(payload)` for a tap your push library reports. It needs no code: `HailbellPush.onOpen` is not called for these while the board is on. After a cold start it waits for JS to `configure` and `identify` and for the session, a few seconds at most, so it opens for the person who is signed in. If the request is gone the board's list opens. If the app's board is off the push is treated like a campaign push: on iOS `HailbellPush.onOpen` gets it, and on Android, where the SDK opens campaign pushes itself, its link opens, or the app. Calling `Hailbell.reset()` at startup while nobody is signed in doesn't cancel the tap; a sign-out or another user does.

**Going back from the chat.** The chat opened from the board goes back to the board with the system back gesture on Android and, from the next release, with the edge swipe on iOS too (before that, only its back button did on iOS). It needs no code.

Not in this release: a component that places the board inside your own screen, for example as a tab. The board opens over the app, full screen, with its own close button. Native apps can embed it (`HailbellRequestsView` in SwiftUI, `HailbellRequests` in Compose).

### Usernames and profile pictures (1.7.0)

If people have a public name and a picture in your app, such as "Night Owl 42" with an avatar, the board can show those instead of a first name. Pick **Names and pictures from your app** under *Names on posts* in the board's settings in the dashboard, and tell Hailbell who the person is (native SDK 1.10.0):

```ts
Hailbell.setProfile({ name: 'Night Owl 42', photoUrl: 'https://cdn.example.com/avatars/42.png' });
```

- **What to pass.** The name other users know them by (up to 40 characters) and the address of their picture. The picture must be a public `https` address of at most 500 characters; anything else counts as no picture. The device loads it straight from that address, and Hailbell never fetches or stores it. Everyone on the board can see both, so pass only what is already public in your app.
- **When to call it.** Whenever you know them: before or after `identify`, at every launch, signed in or not. It is kept on the device, and the same values again do nothing. A field left out, `null` or empty is cleared, and `Hailbell.setProfile({})` removes the profile.
- **What shows.** A round picture before the name on their requests and comments, and "Shown as Night Owl 42" with the picture in the new-request form. Someone without a profile shows their first name (Emma), and a picture that fails to load leaves the name alone. A username made up only of your app's name and words like admin, support or team is not shown: that person shows their first name instead.
- **Post anonymously still works.** The switch in the new-request form hides both the name and the picture on that request and on its author's comments under it.
- **Two rules.** Call `Hailbell.reset()` at sign-out, and call `setProfile` after `identify` whenever the signed-in user changes. `reset()`, `deleteData()` and an `identify` for a different person forget the profile on the device and send nothing, so what Hailbell holds changes only when you call `setProfile` with the next person's name and picture. If your app signs users in with a plain user id (no identity token or Firebase), Hailbell knows one person per install: when the user id changes and you set no profile for the new person, Hailbell takes the last person's name and picture off.

A request or comment keeps the name and picture it was posted with. Users on an older version of your app see first names and no pictures.

## Light or dark, gradient and haptics

From 1.6.0 (native SDK 1.9.0), with no code changes:

- **Automatic appearance.** On iOS, chat, Requests and bug reports follow light and dark mode changes while open starting with plugin 1.8.1. Fixed choices still take priority. Hailbell uses `Hailbell.darkMode` when you set it, else the dashboard's **Chat design › Light and dark** when it says *Always light* or *Always dark*, else the look of the native screen that opened Hailbell. An app that draws its own fixed theme in JavaScript while the native screen follows the phone should still set `Hailbell.darkMode`. On Android, a screen opened from a notification tap takes the look your app last opened Hailbell with.
- **Gradient background.** In the dashboard's **Chat design › Colors**, *Gradient to* and *Gradient direction* under *Chat background* make the background a gradient, for light and for dark. The chat and every Requests screen paint it. Text colors follow light or dark mode, so keep both colors light in the light palette and dark in the dark one.
- **Haptics** on the controls of the chat and Requests screens. On Android the phone's touch feedback setting decides whether they are felt.
- **Post anonymously.** When the board shows first names, the new-request form has a *Post anonymously* switch for a user whose name Hailbell knows ("Shown as Emma" or "Your name won't be shown"), remembered on the device. Other users see no name on that request or on its author's comments under it; your team still sees who posted it.

Known limits: iOS system confirmation dialogs take the phone's look; on a fresh install with *Always light* or *Always dark* in the dashboard, the first open can change look once, when the first session answers; the sort and More menus on iOS give no tap when they open.

## HailbellPush

| API | Use |
| --- | --- |
| `requestPermission({ provisional? }): Promise<boolean>` | Asks for notification permission (iOS, Android 13+); on iOS it also registers with APNs. |
| `canNotify(): Promise<boolean>` | Whether notifications are allowed. |
| `setTags(record)` | Key/value data for segments and `{{tag.x}}`; `null` removes a tag. |
| `setMarketing(enabled)` / `optOut()` | Promotional opt-in (saved and sent with every subscribe), or stop all pushes to this device. |
| `handleMessage(message): Promise<boolean>` | Pass every received push, foreground and background. On Android it shows campaign pushes and foreground replies. False for pushes that aren't Hailbell's. |
| `isHailbell(payload): boolean` | True for Hailbell pushes, in any library's shape. |
| `onOpen = (notification) => boolean` | iOS: a tapped campaign push. Return true when you routed its link; otherwise Hailbell opens it. |
| `clearBadge(appGroup?)` | iOS: resets the badge the notification service extension keeps. |
| `offersChannel` | Android: the app's own channel for campaign pushes. Set before `configure`, or with the plugin. |

Every payload argument takes what a push library hands you: a React Native Firebase `RemoteMessage`, an expo-notifications `Notification`, `NotificationResponse` or background task payload, or a raw data map.

## Edited and deleted replies

Your team can edit or delete a reply after sending it (dashboard). The chat shows the new wording, with "Edited" under it when the customer had already read the old one, and "This message was deleted" in place of a deleted reply, in the customer's language. Both arrived in 1.1.3; earlier versions show the new wording without the label, and a deleted reply as that line in English. Nothing to set up.

## Config plugin

```json
["@hailbell/react-native", {
  "appId": "app_...",
  "baseUrl": "https://api.hailbell.com",
  "ios": { "appId": "app_...", "pushNotifications": true, "notificationService": { "appGroup": "group.com.yourcompany.yourapp" } },
  "android": { "appId": "app_...", "offersChannel": "offers" }
}]
```

| Option | Writes |
| --- | --- |
| `appId`, `ios.appId`, `baseUrl` | `HailbellAppId` and `HailbellBaseURL` in Info.plist |
| `appId`, `android.appId`, `baseUrl`, `android.offersChannel` | `com.hailbell.APP_ID`, `BASE_URL` and `OFFERS_CHANNEL` meta-data in the manifest |
| `ios.pushNotifications` (default true) | `aps-environment` in the entitlements |
| `ios.notificationService` | A `HailbellNotificationExtension` target running the Swift SDK's `HailbellNotificationService`, the App Group on both targets, and the EAS `appExtensions` entry |
| always | iOS deployment target and Android `minSdkVersion` raised to 16.0 and 26 when lower, never lowered |

## How it's built

**Expo Modules API.** The native side is an [Expo module](https://docs.expo.dev/modules/overview/) in Swift and Kotlin, chosen over a Turbo Module because:

- The native SDKs are Swift and Kotlin, and so is an Expo module. A Turbo Module needs a codegen spec and an Objective-C++ layer on iOS around Swift code.
- Expo modules can hook into the app delegate and `Application.onCreate` without the app editing native code. The package uses that to configure Hailbell at launch, pick up the APNs token and set the notification delegate, which apps on native SDKs do by hand.
- The config plugin, autolinking and New Architecture support come with it, and it works the same in Expo and, after `npx install-expo-modules`, in bare React Native apps.

**One copy of the native code.** The package compiles the Swift and Kotlin SDKs themselves. `scripts/sync-native.mjs` copies `sdk/swift/Sources` into `ios/Vendor`, `sdk/android/hailbell/src/main` into `android/src/vendor`, and the notification service class into `plugin/vendor`, and writes the Android dependencies from the SDK's `build.gradle.kts`. The copies are git-ignored and made on `npm install` and before `npm pack`, so a published package carries them. A test fails when the copies differ from the SDKs.

**Threads.** JS calls arrive on React Native's threads, so the native side queues each one on the main thread in order, where the SDKs run. Events (unread count, offer taps, Firebase token requests, campaign taps) go back to JS through the module's event emitter.

## Files

| File | What it holds |
| --- | --- |
| `src/Hailbell.ts`, `src/HailbellPush.ts` | The public API |
| `src/payload.ts` | Reads pushes from React Native Firebase, expo-notifications and raw data maps |
| `src/unread.ts`, `src/taps.ts` | The unread store and hook; routing for tapped campaign pushes |
| `src/NativeHailbell.ts` | The native module's types, and the no-op fallback for Expo Go and web |
| `ios/HailbellModule.swift`, `ios/HailbellBridge.swift` | The iOS module over the Swift SDK |
| `ios/HailbellAppDelegate.swift`, `ios/HailbellNotificationDelegate.swift` | Launch configuration, the APNs token, and taps on Hailbell pushes |
| `android/src/main/java/com/hailbell/reactnative/` | The Android module over the Kotlin SDK, and launch configuration |
| `plugin/src/` | The config plugin |
| `scripts/sync-native.mjs` | Copies the native SDKs into the package |
| `example/` | An Expo app with every call and expo-notifications push |

## Development

```sh
cd sdk/react-native
npm install            # also copies the native SDKs and builds build/ and plugin/build/
npm test               # Jest: the JS layer, the config plugin and the native copies
npm run typecheck
cd example && npm install && npx expo run:android   # or run:ios on a Mac
```

After changing `sdk/swift` or `sdk/android`, run `npm run sync-native` and rebuild the example.
