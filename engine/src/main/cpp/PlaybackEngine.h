// SPDX-License-Identifier: GPL-3.0-or-later
//
// Production Audio Engine (ADR 4, ADR 13). Plays one audio file (Backing Audio) with play /
// pause / seek. In Session mode (ticket #8) it runs low-latency streams for as long as the
// Session is open: the microphone is read on the output callback, so playback and recording
// share one timeline, and a Take can be recorded from any Start Position and played back
// against the Backing Audio. Built on the design validated by spike #2.
//
// Timeline: frames at the loaded file's sample rate. Streams are opened at that rate and Oboe
// resamples to the device, so Backing Audio, Takes and positions all use one rate.
//
// Progressive loading: playback may start while the file is still being decoded. Decoded audio
// is appended in fixed-size blocks that are never reallocated; the callback reads up to the
// published decoded frame count. Playing past it outputs silence until more is decoded.
//
// Transpose (ADR 5): in a Session the Backing Audio goes through BackingRenderer (Signalsmith
// Stretch, bypassed at 0 semitones), which the Offline Render of a Mix shares, so its output stays
// sample-aligned with the timeline. Plain playback follows setTranspose live; a recording and Take
// playback keep the Transpose they were started with.
//
// Switching the Backing Audio during free playback (#60): the other one is decoded beside the one that plays,
// which goes on until enough of it is there. Then the callback fades from one to the other at the same
// timeline frames, before the stretcher, so Transpose and the Practice Loop run on across it. The old one is
// freed after that.
//
// Take playback (Review, the Mix Preview) goes through the true-peak limiter the Offline Render shares
// (#44), so a Mix at backing 0 dB doesn't clip; below its ceiling it changes nothing.
//
// Practice Loop (#18): free playback that reaches B goes on at A, through the same BackingRenderer, so
// a transposed loop is as seamless as a plain one.
//
// Monitoring (#9, ADR 13): the dry microphone is added to the output at a level, untransposed, in free
// playback and while recording, never into the Take and not while a Take plays. While it is on, the Session
// output runs on the low-latency path; otherwise on the normal one (ADR 16). A route change switches it off.
//
// Headless (engine tests): no device streams; the caller runs the audio callback with renderHeadless()
// on its own thread, feeding the microphone's frames itself, so the PCM played can be asserted.
//
// Threading: public methods may be called from any non-audio thread; mutating ones are
// serialised by mControlMutex. Audio the callback may read is freed only while the stream is closed, or
// once it was taken out of use and a callback has ended since (awaitCallbackLocked): that is how the Guide
// Vocal and a switched Backing Audio go during playback. The Take buffer is changed only while
// the transport is idle and the callback has acknowledged it (enterIdleLocked). The app's instance
// lives as long as the process (it is never destroyed while Oboe's error thread could still call
// back into it); a headless one, which has no streams, is freed by its owner.
#pragma once

#include <oboe/Oboe.h>

#include <algorithm>
#include <atomic>
#include <cstdint>
#include <memory>
#include <mutex>
#include <string>
#include <vector>

#include "BackingRenderer.h"
#include "Limiter.h"

namespace meavox {

enum class Transport : int32_t {
    Idle = 0,
    Playing = 1,
    Recording = 2,
    PlayingTake = 3,
};

class PlaybackEngine : public oboe::AudioStreamDataCallback, public oboe::AudioStreamErrorCallback {
public:
    explicit PlaybackEngine(bool headless = false) : mHeadless(headless) {}
    ~PlaybackEngine() override;

    // Headless only: runs the audio callback once for [frames] of interleaved stereo [out], with [inFrames]
    // of mono [in] as what the microphone heard meanwhile (once the input is enabled).
    void renderHeadless(float *out, int32_t frames, const float *in = nullptr, int32_t inFrames = 0);

    // Starts a new load (stopping playback and releasing the previous song and Take first):
    // decoded PCM at the file's own rate, 1..n channels interleaved. [estimatedFrames] (0 if
    // unknown) is reported as the duration until the load completes. Returns the load's id, never 0.
    int64_t beginLoad(int channels, int sampleRate, int64_t estimatedFrames);
    // Returns false once the reserved capacity is exhausted (the rest is dropped) or [load] is gone: stop decoding.
    bool appendLoad(int64_t load, const float *interleaved, int frames);
    // Marks the load complete; the duration becomes exact.
    void endLoad(int64_t load);
    // Stops playback and frees what is loaded, if it is [load]; whatever it is for 0.
    void discardLoad(int64_t load);

    // --- Switching the Backing Audio (#60) ---
    enum class SwitchResult : int32_t { Pending = 0, Switched = 1, Gone = 2 };
    // Starts loading the Backing Audio that replaces the loaded one once enough of it is decoded, without
    // interrupting playback: sample-aligned with it. [withGuide]: it comes with a Guide Vocal, so it waits
    // for that too (beginGuideLoad). Never under a recording or a playing Take. Returns its load id, or 0 if
    // nothing is loaded, the rate differs, or another switch isn't finished or cancelled yet.
    int64_t beginSwitch(int channels, int sampleRate, int64_t estimatedFrames, bool withGuide);
    // Call until it isn't Pending: once [load] plays alone, frees the Backing Audio before it.
    SwitchResult finishSwitch(int64_t load);
    // Drops [load] if playback hasn't begun to change over to it; returns whether it did.
    bool cancelSwitch(int64_t load);

    // Returns false if nothing is loaded or the output stream could not be started.
    bool play();
    void pause();
    void seekTo(int64_t frame);
    // Transpose of plain playback in semitones (−6…+6), applied live; reset when the Session ends.
    void setTranspose(int semitones);
    // Practice Loop (#18): free playback before [endMs] goes on at [startMs] once it reaches it,
    // without a gap. Applied live, and kept in ms across loads (each file's rate may differ); cleared
    // when the Session ends.
    void setPracticeLoop(int64_t startMs, int64_t endMs);
    void clearPracticeLoop();

    // --- Session mode ---
    // Entering opens low-latency streams that keep running; leaving closes the microphone and
    // drops the Take.
    void setSessionMode(bool enabled);
    // Opens the microphone (Session mode only; needs the RECORD_AUDIO permission).
    bool enableInput();
    void setInputGain(float linear);
    // Monitoring (#9): reopens the Session's streams on the low-latency output path while it is on, the normal
    // path otherwise (ADR 16), which pauses playback. Returns whether it is on.
    bool setMonitoring(bool enabled);
    // Level of Monitoring, 0..1.
    void setMonitoringLevel(float level);
    bool monitoring() const { return mMonitoring.load(); }
    // Output + input latency as the platform reports it now; 0 without both streams (ADR 13).
    int64_t reportedLatencyFrames();
    // Backing Audio gain while the held Take plays (Review Balance); recording is unaffected.
    void setReviewBackingGain(float linear);
    // Gain of the held Take while it plays (a Mix Preview's vocal level); 1 until set.
    void setTakeGain(float linear);
    // Alignment of the playing Take (see playTake), applied from the next callback.
    void setTakeAlignment(int64_t alignmentFrames) { mTakeAlignment.store(alignmentFrames); }
    // Plays from [fromFrame] at [transpose] and records the microphone into a new Take. False without input.
    bool startRecording(int64_t fromFrame, int transpose);
    // Stops recording (if running); the captured Take stays held.
    void stopRecording();
    // Plays the held Take with the Backing Audio at [transpose], from the Take's start until the Take ends.
    bool playTake(int64_t alignmentFrames, int transpose);
    void clearTake();
    // Replaces the held Take with stored audio (mono, at the timeline rate).
    bool beginTakeLoad(int64_t startFrame, int sampleRate, int64_t estimatedFrames);
    void appendTakeLoad(const float *interleaved, int frames, int channels);
    // Writes the held Take as mono 24-bit FLAC. False on I/O or encoder errors.
    bool writeTakeFlac(const std::string &path);

    // --- Mix Preview (#16) and the Guide Vocal (#16, #18) ---
    // Vocal Effects on the held Take while it plays, applied live (none until set). Take playback
    // runs on [tailFrames] past the Take's end, so a reverb rings out.
    void setVocalEffects(VocalEffects effects, int64_t tailFrames);
    // Starts loading the Guide Vocal of the Backing Audio [load]: a Vocal Stem at its rate, added to it
    // before the stretcher in every transport (never into the recorded Take). Drops one held before,
    // without interrupting playback. False if the rate doesn't match or [load] is gone.
    bool beginGuideLoad(int64_t load, int channels, int sampleRate);
    // Returns false once the reserved capacity is exhausted (the rest is dropped) or [load] is gone: stop decoding.
    bool appendGuideLoad(int64_t load, const float *interleaved, int frames);
    // No more of it comes, also if it couldn't be read: a switch doesn't wait for it any longer.
    void endGuideLoad(int64_t load);
    void clearGuide();
    // Level of the Guide Vocal against the Backing Audio, 0..1; 0 until set.
    void setGuideLevel(float level) { mGuideLevel.store(level); }
    int64_t guideDecodedFrames();

    Transport transport() const { return mTransport.load(); }
    bool isPlaying() const { return mTransport.load() != Transport::Idle; }
    int64_t positionFrames() const { return mPosition.load(); }
    int64_t durationFrames();
    int64_t decodedFrames();
    // The id of the Backing Audio that plays; 0 if none is loaded.
    int64_t audibleLoad();
    int32_t sampleRate() const { return mSampleRate.load(); }

    bool inputEnabled() const { return mInputOpen.load(); }
    // Decaying peak after gain, and the number of clipped callbacks so far.
    float inputPeak() const { return mInputPeak.load(); }
    int64_t clipCount() const { return mClipCount.load(); }
    int32_t outputDeviceId();
    int32_t inputDeviceId();
    int64_t takeStartFrame() const { return mTakeStart; }
    int64_t takeFrames() const { return mTakeFrames.load(); }
    // Output + input latency as reported when the last recording started (ADR 13).
    int64_t takeReportedLatencyFrames() const { return mTakeLatency; }
    // Frames of microphone input dropped to undo output xruns during the last recording.
    int64_t takeXRunCorrectionFrames() const { return mXRunCorrection.load(); }

    oboe::DataCallbackResult onAudioReady(oboe::AudioStream *stream, void *audioData, int32_t numFrames) override;
    void onErrorAfterClose(oboe::AudioStream *stream, oboe::Result error) override;

private:
    static constexpr int64_t kBlockFrames = 1 << 16;  // ~1.5 s at 44.1 kHz, 512 KiB stereo float
    static constexpr int kDrainCallbacks = 10;        // empty the input after a (re)start
    static constexpr int kXRunMeasureCallbacks = 16;  // measure input backlog after an xrun
    static constexpr int kLostInputCallbacks = 50;    // a deficit this old (~200 ms) was lost, not late

    // Decoded audio as interleaved stereo, held in blocks. The pointer table is reserved up front, so
    // appending never reallocates it while the callback reads; what is below decoded() is immutable.
    class DecodedFrames : public StereoFrames {
    public:
        DecodedFrames() = default;
        ~DecodedFrames() override { clear(); }
        DecodedFrames(const DecodedFrames &) = delete;
        DecodedFrames &operator=(const DecodedFrames &) = delete;

        // Expects up to [blocks] blocks of audio with [channels].
        void begin(int channels, size_t blocks);
        // Returns false once the capacity is exhausted, or if no more is expected.
        bool append(const float *interleaved, int frames);
        void end();
        // The callback sees nothing decoded from its next run on; clear() after that frees it.
        void hide();
        void clear();

        // For the callback: complete() first, and the decoded() read after it is final if that was set.
        bool complete() const { return mComplete.load(std::memory_order_acquire); }
        int64_t decoded() const { return mDecoded.load(std::memory_order_acquire); }
        size_t capacity() const { return mBlocks.capacity(); }
        const float *at(int64_t frame, int64_t &contiguous) const override {
            const int64_t inBlock = frame % kBlockFrames;
            contiguous = kBlockFrames - inBlock;
            return mBlocks[static_cast<size_t>(frame / kBlockFrames)] + inBlock * 2;
        }

    private:
        std::vector<float *> mBlocks;
        int mChannels = 0;  // > 0 while more is expected
        std::atomic<int64_t> mDecoded{0};
        std::atomic<bool> mComplete{false};
    };

    // One Backing Audio with the Guide Vocal that belongs to it.
    struct Loaded {
        int64_t id = 0;
        int64_t estimated = 0;   // frames, until the audio is complete
        bool withGuide = false;  // a switch to it waits for the Guide Vocal too
        DecodedFrames audio;
        DecodedFrames guide;

        int64_t durationFrames() const {
            return audio.complete() ? audio.decoded() : std::max(audio.decoded(), estimated);
        }
        // Whether everything up to timeline frame [frame] is decoded, or all there is.
        bool readyUpTo(int64_t frame) const {
            return (audio.complete() || audio.decoded() >= frame) &&
                   (!withGuide || guide.complete() || guide.decoded() >= frame);
        }
    };

    // A switch of the Backing Audio from mCurrent to mNext. The control thread moves it None → Pending and
    // back (cancelled), the callback Pending → Fading → Done (or straight to Done while nothing is heard), and
    // the control thread Done → None, with mNext as the new mCurrent.
    enum class SwitchState : int32_t { None, Pending, Fading, Done };

    // Free playback within the Practice Loop, as BackingRenderer reads it (#18): from B on, the frames
    // from A again, so the stretcher's read-ahead wraps with it. The last frames before B fade over to
    // those just before A, so going on at A continues the sound without a click. Callback only, after prepare().
    class LoopedFrames : public StereoFrames {
    public:
        LoopedFrames();
        void prepare(const StereoFrames &inner, int64_t start, int64_t end, int64_t fade) {
            mInner = &inner;
            mStart = start;
            mEnd = end;
            mFade = fade;
        }
        const float *at(int64_t frame, int64_t &contiguous) const override;

    private:
        static constexpr int64_t kScratchFrames = 4096;
        const StereoFrames *mInner = nullptr;
        int64_t mStart = 0;
        int64_t mEnd = 0;
        int64_t mFade = 0;
        mutable std::vector<float> mScratch;  // one fade at a time, like GuidedFrames
    };

    // The Backing Audio with the Guide Vocal added at a level, as BackingRenderer reads it (#16): summed
    // before the stretcher, so the Guide Vocal is transposed with it. Callback only, after prepare().
    class GuidedFrames : public StereoFrames {
    public:
        GuidedFrames();
        void prepare(const StereoFrames &backing, const StereoFrames &guide, int64_t guideDecoded, float level) {
            mBacking = &backing;
            mGuide = &guide;
            mGuideDecoded = guideDecoded;
            mLevel = level;
        }
        const float *at(int64_t frame, int64_t &contiguous) const override;

    private:
        static constexpr int64_t kScratchFrames = 4096;
        const StereoFrames *mBacking = nullptr;
        const StereoFrames *mGuide = nullptr;
        int64_t mGuideDecoded = 0;
        float mLevel = 0.0f;
        mutable std::vector<float> mScratch;  // one sum at a time: BackingRenderer copies before its next at()
    };

    // The section of the timeline free playback repeats, in frames; none if [end] is 0.
    struct Loop {
        int64_t start = 0;
        int64_t end = 0;
        int64_t fade = 0;
    };

    // One Backing Audio as the callback plays it: with its Guide Vocal and the Practice Loop. Callback only.
    class LoadedSource {
    public:
        const StereoFrames &prepare(const Loaded &load, float guideLevel, const Loop &loop);

    private:
        GuidedFrames mGuided;
        LoopedFrames mLooped;
    };

    // The changeover of a switch, as BackingRenderer reads it (#60): the old Backing Audio until
    // [fadeFrom], then fading over to the new one. Callback only, after prepare().
    class SwitchedFrames : public StereoFrames {
    public:
        SwitchedFrames();
        void prepare(const StereoFrames &before, const StereoFrames &after, int64_t beforeReadable, int64_t fadeFrom, int64_t fade) {
            mBefore = &before;
            mAfter = &after;
            mBeforeReadable = beforeReadable;
            mFadeFrom = fadeFrom;
            mFade = fade;
        }
        const float *at(int64_t frame, int64_t &contiguous) const override;

    private:
        static constexpr int64_t kScratchFrames = 4096;
        const StereoFrames *mBefore = nullptr;
        const StereoFrames *mAfter = nullptr;
        int64_t mBeforeReadable = 0;
        int64_t mFadeFrom = 0;
        int64_t mFade = 0;
        mutable std::vector<float> mScratch;  // one fade at a time, like GuidedFrames
    };

    bool startStreamLocked();
    bool openSessionStreamsLocked();
    void closeStreamLocked();
    void awaitCallbackLocked();
    Loaded *audibleLocked() const;
    Loaded *findLocked(int64_t load) const;
    Loaded *newLoadedLocked(int channels, int64_t estimatedFrames);
    void freeLoadedLocked();
    bool cancelPendingSwitchLocked();
    void completeSwitchLocked();
    void releaseGuideLocked(Loaded &load);
    bool practiceLoop(int64_t &start, int64_t &end) const;
    void applyPracticeLoopLocked();
    void enterIdleLocked();
    bool startTransportLocked(int64_t fromFrame, Transport transport, int transpose);
    void configureStretchLocked(int32_t sampleRate);
    int64_t reportedLatencyFramesLocked();

    bool hasInputLocked() const { return mHeadless ? mInputOpen.load() : mInput != nullptr; }
    int readInput(int numFrames);
    int readDeviceInput(int numFrames, int32_t capacity);
    void monitorInput(float *out, int numFrames, int numIn);
    void trackXRuns();
    void runCallback(float *out, int32_t numFrames);
    SwitchState advanceSwitch(Transport transport, int64_t start, int32_t numFrames, bool seeked, int transpose, int64_t loopEnd);
    int64_t switchFadeFrames() const;

    const bool mHeadless = false;
    std::mutex mControlMutex;
    std::shared_ptr<oboe::AudioStream> mStream;
    std::shared_ptr<oboe::AudioStream> mInput;

    // Owned by the control thread, read by the callback. What plays is mNext once a switch is Fading or
    // Done, mCurrent otherwise (audibleLocked).
    std::atomic<Loaded *> mCurrent{nullptr};
    std::atomic<Loaded *> mNext{nullptr};
    std::atomic<SwitchState> mSwitch{SwitchState::None};
    int64_t mLastLoad = 0;
    std::atomic<int64_t> mCallbacks{0};  // callbacks ended so far (awaitCallbackLocked)
    // Callback only: the frames played since the changeover began, and its sources.
    int64_t mSwitchPlayed = 0;
    LoadedSource mSource;
    LoadedSource mFadingSource;
    SwitchedFrames mSwitched;

    std::atomic<int32_t> mSampleRate{0};
    std::atomic<Transport> mTransport{Transport::Idle};
    std::atomic<bool> mIdleAck{false};
    std::atomic<int64_t> mPosition{0};
    std::atomic<int64_t> mSeekRequest{-1};

    // Transpose (ADR 5). The renderer is used by the callback only, except for
    // configureStretchLocked() while the stream is closed.
    std::atomic<int32_t> mPlayTranspose{0};       // plain playback, follows setTranspose()
    std::atomic<int32_t> mTransportTranspose{0};  // recording and Take playback, fixed at their start
    BackingRenderer mBacking;

    // Practice Loop as set, in ms (none if the end isn't after the start), and as the callback reads
    // it: start << 32 | end in frames at the loaded rate, 0 for none (one atomic, so it never sees half a change).
    int64_t mLoopStartMs = 0;
    int64_t mLoopEndMs = 0;
    std::atomic<int64_t> mLoop{0};

    // Session mode.
    bool mSession = false;
    bool mInputWanted = false;
    std::atomic<bool> mInputOpen{false};
    std::atomic<float> mInputGain{1.0f};
    std::atomic<float> mReviewBackingGain{1.0f};
    std::atomic<float> mTakeGain{1.0f};
    std::atomic<float> mInputPeak{0.0f};
    std::atomic<int64_t> mClipCount{0};
    std::vector<float> mInputBuffer;  // sized when the input opens; callback only
    std::vector<float> mDropBuffer;
    int mDrainLeft = 0;
    bool mCushion = false;  // skip one read after draining, so reads don't race the input's writes
    // Monitoring (#9): read by the callback; switched with the streams closed (setMonitoring).
    std::atomic<bool> mMonitoring{false};
    std::atomic<float> mMonitorLevel{0.0f};
    // Headless: the microphone frames for the callback running now (renderHeadless).
    const float *mHeadlessIn = nullptr;
    int32_t mHeadlessInFrames = 0;

    // Take: mono, index i = timeline frame mTakeStart + i while recording.
    std::vector<float> mTake;
    std::atomic<int64_t> mTakeFrames{0};
    int64_t mTakeStart = 0;
    // While recording (audio thread): input is written contiguously at mTakeCursor, which
    // follows the output. A deficit (input arrived late) is read on top of the next callbacks.
    int64_t mTakeCursor = 0;
    int64_t mTakeDeficit = 0;
    int mDeficitCallbacks = 0;
    int64_t mTakeLatency = 0;
    std::atomic<int64_t> mTakeAlignment{0};

    // Mix Preview (#16). The chain is the callback's, configured while the stream is closed; it is
    // reset when Take playback starts and follows mEffectsBits (reverb | compression << 2 | high-pass << 3).
    VocalChain mEffects;
    // The true-peak limiter on the sum while a Take plays (#44), configured with mEffects and reset with it.
    TruePeakLimiter mLimiter;
    std::atomic<int32_t> mEffectsBits{0};
    std::atomic<int64_t> mTakeTail{0};
    std::atomic<float> mGuideLevel{0.0f};

    // Xrun correction while recording (audio thread, ADR 13): an output underrun delays the
    // output without delaying the microphone, so the input backlog grows by the frames lost.
    int32_t mLastOutXRuns = -1;
    int32_t mBacklogFloor = INT32_MAX;
    int32_t mXRunBacklogMin = INT32_MAX;
    int mXRunMeasureLeft = 0;
    std::atomic<int64_t> mXRunCorrection{0};
};

}  // namespace meavox
