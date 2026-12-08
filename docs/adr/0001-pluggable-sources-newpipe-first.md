# 1. Pluggable Sources, NewPipeExtractor first, sideloaded distribution

- Status: Accepted, amended by [ADR 11](0011-license-gpl-3.md) (GPL-3.0-or-later) and [ADR 24](0024-two-apps-meavox-and-meavox-max.md) (two apps)
- Date: 2026-11-14

## Context
MeaVox has to find music videos on several platforms and get their audio out. Platform terms (YouTube in particular) forbid downloading streams, and the Play Store rejects apps that do it. Extractor libraries break whenever a platform changes something.

## Decision
- Define a `Source` abstraction from the start: *search → candidates → resolve to a stream/file*.
- First implementation: **NewPipeExtractor** (YouTube, SoundCloud, Bandcamp, PeerTube, …).
- A **local-file Source** (file picker / Android "Share to") is part of the core.
- Distribution starts as **sideload / F-Droid / GitHub releases**. Network extractors live in their own build flavor/module, so a Play-Store-safe flavor (local Sources only) stays possible later.

## Consequences
- NewPipeExtractor is **GPL-3.0**. Any APK that bundles it must be distributed under GPL-3.0. The repo is MIT today. Options: keep the core MIT and license the extractor module and that flavor's APK as GPL-3.0, or relicense the whole project as GPL-3.0. *(To be decided.)*
- Extractor breakage is expected; the extractor must be updatable without touching the rest of the app.
- The user is responsible for complying with platform terms when using network Sources.

## Note: two apps (#21, 2026-11-27)
The Play-Store-safe flavor this ADR kept possible is now an app of its own: **MeaVox** (`local` flavor, Local File Source only)
goes to Google Play, and **MeaVox Max** (`network` flavor, with the NewPipe Sources) is distributed through F-Droid and GitHub
Releases, as decided here. See ADR 24.

## Note: SoundCloud (#30, 2026-12-08)
- SoundCloud is a Source next to YouTube and Bandcamp, searched for tracks only. It was left out of #6 because it serves songs over
  HLS only; the downloader now reads that (ADR 10).
- **Only songs that can be downloaded are found.** Go+ songs, songs blocked in the user's country and songs served only with DRM are
  left out. NewPipeExtractor (0.27.1) tells these only when a song is resolved, so `SoundCloudResults` reads SoundCloud's own answer to
  the search, which the extractor asked for anyway: each song's policy, its formats and its ID (which would otherwise take a request
  per result). What is left out makes room: the search goes on until it has 10 results, for at most 5 pages. An answer that can't
  be read this way fails the search rather than offering everything.
- A shared link to a Go+ song says that it isn't available. An encrypted playlist is refused.
- NewPipeExtractor hides some failed requests: it leaves out a stream whose link it couldn't ask for, or reports a busy server as an
  answer it can't read. `NoticingDownloader` remembers how the requests went, so such a failure is retried, and a broken connection
  doesn't lead to a stream of lower quality, for which an interrupted download would start over.
