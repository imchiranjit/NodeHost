# Android background execution

User-initiated starts post an ongoing foreground hosting notification. It shows active server and connector counts and has actions to open NodeHost and stop managed work. The supervisor and process handles belong to the Android process, so Activity destruction and Flutter reconnects preserve hosting while that process lives.

The manifest declares `specialUse` for long-running user-initiated server hosting. There is no media playback or data sync service classification. Android may stop the process under power, memory or foreground-service policy. App settings link to Android battery optimization settings and allow requesting notification access. A partial wake lock is off by default and holds only while opted in and a server process is active. The service releases it when idle or destroyed.

## Reboot restoration

Enable boot restoration in Settings and opt in each project in its project settings. The non-direct-boot receiver reacts to `BOOT_COMPLETED` after user storage is unlocked. Project starts check dependencies and credentials and follow per-project delays, the app limits and sequential readiness. Disable restoration or stop a pending project to prevent its launch. A project’s **Restore its tunnel on boot** control separately authorizes public exposure. Connector configuration still has to be enabled.

If the OS rejects a boot foreground-service start, NodeHost can post a notification where notification permission permits. Open Settings and choose **Restore boot projects** for a user-initiated attempt. Force-stop is respected. A physical reboot was outside the authorized test actions. See the device report for verified background behavior and its duration.

[Android foreground-service start restrictions](https://developer.android.com/develop/background-work/services/fgs/restrictions-bg-start) · [Foreground-service types](https://developer.android.com/develop/background-work/services/fgs/service-types)
