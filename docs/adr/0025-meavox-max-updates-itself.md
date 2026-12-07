# 25. MeaVox Max updates itself from GitHub Releases, once the user confirms

- Status: Accepted (amends ADR 10, ADR 24)
- Date: 2026-12-07

## Context
ADR 24 publishes MeaVox Max on GitHub Releases. Nobody who installed it from there learned of a new version, and updating
meant downloading the APK and opening it by hand (#61). MeaVox is updated by Google Play, which forbids apps to update
themselves, and MeaVox Max from F-Droid by F-Droid, whose key an APK from GitHub doesn't match.

F-Droid's inclusion policy (read 2026-12-07) allows an app to download executables such as its own updates only with explicit,
opt-in consent that says F-Droid's checks are bypassed. Its "Tracking" anti-feature covers update checks without the user's
knowledge, not ones that are opt-in and off by default.

## Decision
- **Only in MeaVox Max.** The check and its rules are the module `updates`, which only the `network` flavor contains, like the
  permission `REQUEST_INSTALL_PACKAGES`. A test on the merged manifest of `local` keeps it so (`NoUpdatesInMeaVoxTest`).
- **Not for installations from F-Droid.** The app offers updates only if it is signed with the project's release certificate
  and wasn't installed by an F-Droid client. Otherwise Settings shows nothing of it. So a debug build doesn't offer them either.
- **When it checks** (owner's decision): on a button in Settings → About, and once a day if the user switches that on. The
  automatic check is **off** by default, since it contacts GitHub. If it fails, it stays silent until the next day.
- **Where it shows** (owner's decision): in Settings, and as a notification of the automatic check, which leads there. Switching
  the automatic check on asks for the notification permission, besides the one time ADR 10 asks for it; without it only
  Settings shows the update.
- **"Not now"** (owner's decision), or swiping the notification away: that version isn't notified again, only a later one.
  Settings goes on offering it. Without an answer the next day's check notifies it again.
- **Nothing is downloaded before the user confirms.** The download (over 100 MB) is a foreground job, so it goes on outside the
  app. It ends in Android's package installer, which asks for its own confirmation, and the first time for the permission to
  install from MeaVox Max. If the user cancels there, "Install" in Settings opens it again without another download, also after
  a restart of the app. If the app isn't on screen when the download ends, Android doesn't let it open the installer; a
  notification then says the update is ready.
- **What is installed** must match the SHA-256 file published with it, and be this app (application ID), signed with the same
  certificate, with a higher `versionCode`. Anything else is deleted, and Settings says why.
- **Which release counts**: the highest version, compared as numbers, among the tags `v<versionName>` of `bluepoke/MeaVox` that
  aren't drafts or pre-releases and have `MeaVox-Max-<versionName>.apk` with its `.sha256`. These names, which
  `release.yml` gives, are now an interface: installed versions look for them.
- **Requests** go to GitHub over HTTPS only and say nothing about the user or the device. The User-Agent is `MeaVox`, because
  Android's default one names the system version and the device's model.
- **Not during a Take.** From the countdown until Keep or Discard, a downloaded update waits, since installing ends the app. It is
  asked again just before Android's dialog opens.
- **After the update** Android starts the app's process again, so a Track in the Track Pipeline goes on, and the APK is deleted.
  The app doesn't open by itself; Android doesn't let it.

## Considered Options
- **GitHub's "latest release"** instead of the list: rejected; it can be a release that isn't the app (`models-1`).
- **Installing without Android's dialog** (possible for an app's own updates from Android 12): rejected; the user should confirm.
- **The automatic check on by default**: rejected by the project owner; it contacts a server without being asked to.
- **The updates' settings in the shared `SettingsRepository`**: rejected; MeaVox would contain settings for what it doesn't have.

## Consequences
- 1.0.0 and earlier can't update themselves; the first version with this has to be installed by hand once.
- A release key that changes, renamed release files or a moved repository cut off installed versions from updates.
- If F-Droid's build becomes reproducible and carries the project's signature, the installer alone tells the two apart.
- A release with a mistake in it can be withdrawn on GitHub: the next check no longer offers it.
