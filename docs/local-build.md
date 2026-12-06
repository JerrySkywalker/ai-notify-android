# AINotify for Android and Wear OS

Run the commands in this guide from the repository root.

One Gradle project builds a phone inbox and a watch companion.

- Phone: Open **Settings → Connect with a Relay invitation** and scan the one-time QR on the desktop, then confirm the Relay address. You can also enter a Relay URL and an inbox or reader token manually. Tap a reply notification to read the stored message.
- The Wear OS inbox shows each reply's AI frontend, device, project, time, and preview. Open a reply and scroll to **View full reply** to retrieve the body when it was shared.
- In paired mode, the phone passes previews and requested replies through the Wearable Data Layer. Both APKs must use the same application ID and signing key. The watch posts its own notifications.
- On the phone, open **Settings → Wear OS** and select **Link watch**. On the watch, open **Review phone request** and confirm the link. The screen on the phone shows the watch's last confirmed settings and the result of sending an update.
- For Wi-Fi forwarding, join the same Wi-Fi on both devices. On the watch, open **Connection → Pair over Wi-Fi** and tap **Generate QR code**. On the phone, open **Settings → Wear OS → Pair watch over Wi-Fi** and scan the code. Request and confirm the link. Cancel or back out on the watch to end that pairing session. The phone needs an active Relay connection and receiver for new messages.
- Choose phone forwarding or a direct Relay already configured on the watch. The phone can also pause reception and hide reply previews on the watch. An offline update is retained on the phone and retried while the management screen is open. You can end the link from either device.
- Tap the inbox connection status to see the active mode. Choose **Set up direct Relay** to enter the Relay URL and reader token. When editing the same Relay, leave the token field empty to keep the saved token. Select **Use phone** to return to paired mode.

For the prototype, reception uses an explicitly started foreground data sync service. Android may stop it, including when its background execution budget is exhausted. Reopen the app to resume and fetch later events.

## Local build

Use JDK 17, Android Platform 36, Build Tools 36.0.0 and two Android Studio AVDs. Run:

```powershell
./scripts/local-ci.ps1 -SdkRoot $env:ANDROID_HOME -JavaHome $env:JAVA_HOME
```

The debug packages use `io.github.jerryskywalker.ainotify.dev` and allow HTTP only on emulator or loopback host addresses. Release builds require HTTPS. APKs are in the individual module's `build/outputs/apk/debug/` directories. Run the AINotify entry repository's local CI for the two-AVD end-to-end check.

The Gradle project layout was adapted from Token Monitor Companion.

## Phone inbox

Use the device and AI frontend chips to narrow the inbox. Create device groups in Settings and combine them with individual devices. Swipe left to archive and right to pin by default. Configure the two directions independently in Settings. The reply menu also supports these actions and can restore a reply from Archive or Trash.

An inbox token syncs message actions over the relay. A reader token allows local phone actions. Device groups, filters and setting choices are stored on each phone. Unsent actions using an inbox token are saved locally until the foreground receiver reconnects.

Choose English, Simplified Chinese or Follow system. Use Light, Dark graphite, AMOLED black or Follow system, along with a jade, blue or violet accent.
