# Fixing breakage after system updates

:repeat: Updated for December 4, 2026.

## General

### Android 17 QPR2
The latest app version based on Android 17 continues to work. The guest agent (along with the new remote desktop support and everything else it handles) is broken, pending a fix.

If the app breaks by complaining about method not found, please make sure to perform the latest adb commands in the [How to use](README.md#how-to-use) section.

## GrapheneOS

### Since 2026070500
New restrictions since around 2026070500 require additional `adb` permission grants. Please search the [How to use](README.md#how-to-use) section for `hidden_api_blacklist_exemptions`.

