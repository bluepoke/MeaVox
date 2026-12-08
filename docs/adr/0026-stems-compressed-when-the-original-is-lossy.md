# 26. Stems are compressed when the Original Audio is lossy

- Status: Accepted (amends ADR 7, ADR 8, ADR 15). Not yet checked on a device: see "Still open"
- Date: 2026-12-08

## Context
ADR 8 stores the stems as 24-bit stereo FLAC. For a 4-minute download (Opus, about 130 kbps, 3 to 4 MB) that is 55 to 90 MB per
Separation Model, about 20 times the Original Audio (#38). Encoded at the Original Audio's bitrate they would be about 4 MB each.

Stems must stay sample-aligned with the Original Audio, or every Take on the Instrumental is shifted (ADR 8, ADR 17). A lossy codec
puts a delay before the audio and fills up its last packet. What of that comes out again depends on the encoder, the muxer and the
decoder of the device.

## Decision
- **Format**, by the Original Audio:
  - lossy at 48 kHz (most downloads): **Opus in WebM**;
  - lossy at any other rate: **AAC-LC in M4A**, since Opus only runs at 48 kHz and stems keep the Original Audio's rate;
  - lossless, or of a kind not known to be lossy: **FLAC**, as before.
- **Bitrate**: that of the Original Audio's audio track, measured from its packets, but at least 128 and at most 320 kbps. The Vocal
  Stem gets the same: the Guide Vocal can be turned up to its level in the Original Audio, and a lower bitrate would save about 1 MB.
- **Encoders**: the platform's, through MediaCodec and MediaMuxer.
- **Alignment is measured, not assumed.** The job decodes the encoded stem with `AudioDecoder`, as playback does, and correlates
  about a second near the start and one near the end with the FLAC stem. Both must match it and give the same offset, and all of
  the audio must be there. Then the offset and the length are written into the file, and `AudioDecoder` hands out exactly those frames.
- **Where they are written**: in the file's last bytes, in an element the containers' readers pass over (an EBML `Void` element in
  WebM, a `free` box in M4A). It is there, empty, before the stem is measured, so the stored file differs from the measured one only
  in these numbers. Other players ignore it.
- **If anything fails, the stem stays FLAC** and the log says why (`MeaVoxStems`): no encoder, an encoder that gets stuck, different
  offsets, missing audio, or a stem too quiet or short to be compared in two places. The Track is Ready all the same. Each stem is judged for itself, so one may be
  FLAC and the other not.
- **In the job**: compressing is the last step of Separation, with its own progress ("Compressing stems"), not a Track Pipeline state
  of its own. Both stems are made ready in the checkpoint directory, first as FLAC, then compressed. Only then are they moved to the
  stems' own directory, right after each other, so a Mix never finds one without the other. The checkpoint goes last. A job that died while compressing compresses again, without separating again.
- **Existing stems stay FLAC.** There is no job that encodes them later. Deleting them on the storage screen and opening the Track
  (ADR 17) makes them again, compressed.

## Considered Options
- **The containers' own trimming** (WebM `CodecDelay` and `DiscardPadding`, an MP4 edit list): rejected. MediaMuxer doesn't write
  all of it and not every decoder follows it, so most stems whose length isn't a whole number of packets would have stayed FLAC.
- **A file beside the stem** for offset and length: rejected; the two could get separated, and the stem would be misaligned.
- **16-bit FLAC** when compressing fails (saves about a third): not built; that should be rare. Worth it if a device always fails.
- **Encoding existing stems in the background**: rejected for now. It needs a job of its own that stays clear of Sessions, Mixes and
  Exports using the same files, for something the user can have by deleting the stems.

## Consequences
- The engine did need a change, unlike #38 expected: the Guide Vocal was read as FLAC only, in the Session, the Mix Preview and the
  Offline Render (ADR 7's note on #16). `AudioDecoder.reader` now reads any stem block by block for it, in all three.
- **Stems decode more slowly** than FLAC, packet by packet (see ADR 8's notes on #41 and #58). Late in a song, loading or switching to
  the Instrumental, or turning the Guide Vocal up, may take longer on a weak device, and compressing adds encoding and decoding both stems to each Separation.
- A Backing Export of the Instrumental, and a Mix on it, holds audio that was encoded twice, and a third time as MP3 or M4A.
- Instrumental + Vocal Stem no longer add up exactly to the Original Audio (ADR 15). Nothing relies on it.
- The offset is that of the device's decoder when the stem was made. If a system update changed how much delay the decoder cuts off,
  stems made before would be shifted, as they would against the Original Audio today. Making them again would fix it.
- Stems of steady, pure tones can't be aligned clearly and stay FLAC.
- The check was tried on a computer with libopus and libfdk-aac at 128 kbps, on synthetic music and recordings at 48 kHz (AAC also
  synthetic at 44.1 kHz): the same offset for all music-like audio (312 frames for Opus, 2,768 and 2,709 for AAC), and steady tones refused.

## Still open
Both are in the [hardware checklist](../hardware-checklist.md):
- **On a device**: whether its encoders, MediaMuxer and decoders get through the check, and how long compressing and loading take.
- **Listening test** of the Instrumental (Fast and Best), also above 11 kHz, which Spleeter leaves in it. If 128 kbps isn't enough,
  raise the lower bound in `StemCompression`.
