# 26. Stems are compressed when the Original Audio is lossy

- Status: Accepted (amends ADR 7, ADR 8, ADR 15)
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
- **Speed**: each buffer costs a round trip to the codec of some milliseconds (ADR 8's note on #58), so the buffers are large. The
  encoder gets about a second of audio at a time. `AudioDecoder` joins up to 120 ms of Opus packets into one packet, as the format
  allows (RFC 6716), in downloads too, and up to 20 AAC packets with ADTS headers, but **only in stems**: told of ADTS, some device's
  decoder might cut off another delay, and existing Takes rely on how other AAC files decoded so far. The samples are the very same
  (`AudioDecoderJoinedPacketsTest`). Both stems are compressed at once.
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
- **Stems decode more slowly** than FLAC: 30 s of audio took 2.7 s as Opus and 0.4 s as AAC on a Galaxy Tab S6 Lite, and less than
  0.1 s as FLAC. Late in a song, loading or switching to
  the Instrumental, or turning the Guide Vocal up, may take longer on a weak device.
- Compressing adds about 30 s to the Separation of a 4-minute song there (measured below).
- A Backing Export of the Instrumental, and a Mix on it, holds audio that was encoded twice, and a third time as MP3 or M4A.
- Instrumental + Vocal Stem no longer add up exactly to the Original Audio (ADR 15). Nothing relies on it.
- The offset is that of the device's decoder when the stem was made. If a system update changed how much delay the decoder cuts off,
  stems made before would be shifted, as they would against the Original Audio today. Making them again would fix it.
- Stems of steady, pure tones can't be aligned clearly and stay FLAC.
- The check was tried on a computer with libopus and libfdk-aac at 128 kbps, on synthetic music and recordings at 48 kHz (AAC also
  synthetic at 44.1 kHz): the same offset for all music-like audio (312 frames for Opus, 2,768 and 2,709 for AAC), and steady tones refused.

## Measured on a device (2026-12-08)
On a Galaxy Tab S6 Lite (SM-P613, Android 14) `CompressedStemsTest` passes with the platform's codecs: Opus stems at 48 kHz (20 s and
4 minutes) and AAC stems at 44.1 kHz (20 s) are as long as the original and have no offset near the start or the end. Compressing
both stems of the 4 minutes took, in a release build:

| | Time |
|---|---|
| packet by packet, one stem after the other | 239 s |
| large buffers and joined packets | 80 s |
| and both stems at once | 30 s |

The audio was synthetic, and a plain split stood in for the Separation Model.

## Checked in the app (2026-12-08)
The project owner checked version 1.2.0 (release build) by hand on the same tablet: compressing, loopback Takes at the start and the end
of a song, the Guide Vocal, and listening to the Instrumental (Fast and Best). All of it was fine, so the lower bound stays at 128 kbps.
- The stems of a song with 4 MB of Original Audio take about 8 MB together, instead of the 86 to 90 MB measured for such songs in #38.
- Switching the Backing Audio late in a song took about 3 s (estimated, not timed).

Only this device was checked. On others the alignment check decides for each stem, and a stem that fails it stays FLAC.
