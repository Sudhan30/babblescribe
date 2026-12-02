# Transcript window regression

## Report and cause

In 0.25.1, the owner could reach Show original recognition but could not scroll farther to reach Transcribe again. On an Android 15 emulator, the page reached its full scroll range, 6900 pixels. The action occupied vertical coordinates 2241 to 2367, while the visible dialog ended at 2201. The dialog had been measured at 2399 pixels. Moving the action into a bottom bar did not correct this mismatch.

The Compose UI 1.7.2 dialog implementation measures a dialog with `usePlatformDefaultWidth = false` from `Configuration.screenHeightDp`, rather than its available window height. Android 15 changed those configuration dimensions to include system bars for apps targeting API 35 or higher. See [Android platform changes](https://developer.android.com/about/versions/15/behavior-changes-15#screen-configuration).

The note, the connection editor and every other dialog now fill an edge to edge window (`decorFitsSystemWindows = false`) and pad themselves once with window insets, which include the keyboard. An earlier fix bounded the height with `View.getWindowVisibleDisplayFrame`, but that value moves with the keyboard and made the window shake when it opened, so it was removed. Recording eligibility and confirmation stay in place. Version 0.25.6 allows screenshots at the owner's request.

## Native check

`TranscriptWindowScrollTestRunner` runs the real app on an emulator with an empty note library and no configured connections. It refuses physical devices and release builds. It adds an isolated synthetic note and recording, then removes them and restores the preferences it changes. It does not confirm a speech request.

Build and install the debug APK and test APK on the empty emulator, then run:

```sh
./gradlew :app:assembleOssDebug :app:assembleOssDebugAndroidTest
adb -s <emulator-serial> install -r -t app/build/outputs/apk/oss/debug/app-oss-debug.apk
adb -s <emulator-serial> install -r -t app/build/outputs/apk/androidTest/oss/debug/app-oss-debug-androidTest.apk
adb -s <emulator-serial> shell am instrument -w -r dev.sudharsana.babblescribe.test/dev.sudharsana.babbleflow.TranscriptWindowScrollTestRunner
```

The runner checks the native window's visible rectangle, reaches the actual scroll maximum with touch gestures in the text and margins, checks the final recognition control, opens the existing choices with a touch, and checks that the saved text is unchanged. Touch events are dispatched to the app's own Android window within its visible rectangle; the test does not invoke a semantic scroll action or set the scroll position. It also checks that the note allows screenshots.

The JVM suite adds separate end of page cases for margin swipes and a focused editor with keyboard insets and larger text. These supplement the native window check. They do not replace phone acceptance.
