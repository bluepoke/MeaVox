// SPDX-License-Identifier: GPL-3.0-or-later
#include "PlaybackEngine.h"

#include <FLAC/stream_encoder.h>
#include <android/log.h>

#include <algorithm>
#include <chrono>
#include <cmath>
#include <thread>

#define LOG_TAG "MeaVoxEngine"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

namespace meavox {

namespace {
constexpr int64_t kMaxBlocksWithoutEstimate = 4096;  // ~100 min at 44.1 kHz
constexpr float kClipLevel = 0.999f;
constexpr int64_t kTakeHeadroomSeconds = 5;          // recording may outlast an estimated duration
constexpr int kFlacBitsPerSample = 24;
constexpr int kFlacChunkFrames = 4096;
constexpr int64_t kLoopFadeDivisor = 100;  // the fade before B: 10 ms
constexpr int64_t kSwitchFadeDivisor = 50;  // changing over to another Backing Audio: 20 ms
// What BackingRenderer may read of a Practice Loop: it never ends.
constexpr int64_t kLoopedReadable = INT64_MAX / 4;
}  // namespace

PlaybackEngine::~PlaybackEngine() {
    std::lock_guard<std::mutex> lock(mControlMutex);
    closeStreamLocked();
    freeLoadedLocked();
}

// Returns once no callback runs that began before the call, so it has seen what was changed before.
void PlaybackEngine::awaitCallbackLocked() {
    if (!mStream) return;  // no callback can be running
    const int64_t ended = mCallbacks.load();
    for (int i = 0; i < 100 && mCallbacks.load() == ended; ++i) {
        std::this_thread::sleep_for(std::chrono::milliseconds(2));
    }
    if (mCallbacks.load() == ended) LOGW("no audio callback ended within 200 ms");
}

void PlaybackEngine::DecodedFrames::begin(int channels, size_t blocks) {
    mBlocks.reserve(blocks);
    mChannels = std::max(1, channels);
    mComplete.store(false);
}

bool PlaybackEngine::DecodedFrames::append(const float *interleaved, int frames) {
    const int ch = mChannels;
    if (ch <= 0 || frames <= 0) return ch > 0;
    int64_t decoded = mDecoded.load();
    bool fits = true;
    for (int i = 0; i < frames; ++i) {
        const int64_t block = decoded / kBlockFrames;
        if (block >= static_cast<int64_t>(mBlocks.size())) {
            if (mBlocks.size() == mBlocks.capacity()) {
                LOGW("audio longer than reserved; truncated at %lld frames", static_cast<long long>(decoded));
                fits = false;
                break;
            }
            mBlocks.push_back(new float[kBlockFrames * 2]);  // within capacity: no reallocation
        }
        float *dst = mBlocks[static_cast<size_t>(block)] + (decoded % kBlockFrames) * 2;
        const float l = interleaved[i * ch];
        dst[0] = l;
        dst[1] = ch > 1 ? interleaved[i * ch + 1] : l;  // mono -> both; >2 -> first two
        ++decoded;
    }
    mDecoded.store(decoded, std::memory_order_release);  // publish after the samples are written
    return fits;
}

void PlaybackEngine::DecodedFrames::end() {
    mChannels = 0;
    mComplete.store(true, std::memory_order_release);  // after the last mDecoded publication
}

void PlaybackEngine::DecodedFrames::hide() {
    mChannels = 0;
    mDecoded.store(0);
}

void PlaybackEngine::DecodedFrames::clear() {
    hide();
    for (float *block : mBlocks) delete[] block;
    std::vector<float *>().swap(mBlocks);
}

// What is heard, or would be.
PlaybackEngine::Loaded *PlaybackEngine::audibleLocked() const {
    const SwitchState state = mSwitch.load();
    return state == SwitchState::Fading || state == SwitchState::Done ? mNext.load() : mCurrent.load();
}

PlaybackEngine::Loaded *PlaybackEngine::findLocked(int64_t load) const {
    for (Loaded *loaded : {mCurrent.load(), mNext.load()}) {
        if (loaded && loaded->id == load) return loaded;
    }
    return nullptr;
}

// Only while no callback can run (the stream is closed).
void PlaybackEngine::freeLoadedLocked() {
    mSwitch.store(SwitchState::None);
    delete mNext.exchange(nullptr);
    delete mCurrent.exchange(nullptr);
}

// Stops the callback reading the Guide Vocal, then frees it, without interrupting playback.
void PlaybackEngine::releaseGuideLocked(Loaded &load) {
    load.guide.hide();
    awaitCallbackLocked();
    load.guide.clear();
}

PlaybackEngine::LoopedFrames::LoopedFrames() : mScratch(static_cast<size_t>(kScratchFrames) * 2) {}

const float *PlaybackEngine::LoopedFrames::at(int64_t frame, int64_t &contiguous) const {
    const int64_t length = mEnd - mStart;
    const int64_t f = frame >= mEnd ? mStart + (frame - mStart) % length : frame;
    const int64_t fadeFrom = mEnd - mFade;
    if (f < fadeFrom) {
        const float *frames = mInner->at(f, contiguous);
        contiguous = std::min(contiguous, fadeFrom - f);
        return frames;
    }
    // Fading over to the frames as far before A as these are before B; before the Track's start, to silence.
    int64_t available = 0;
    const float *here = mInner->at(f, available);
    const int64_t n = std::min({available, mEnd - f, kScratchFrames});
    std::copy_n(here, static_cast<size_t>(n) * 2, mScratch.begin());  // the inner source may reuse its buffer
    for (int64_t i = 0; i < n;) {
        const int64_t before = f + i - length;
        int64_t m = n - i;
        const float *there = nullptr;
        if (before >= 0) {
            int64_t thereContiguous = 0;
            there = mInner->at(before, thereContiguous);
            m = std::min(m, thereContiguous);
        } else {
            m = std::min(m, -before);
        }
        for (int64_t k = 0; k < m; ++k) {
            const float w = static_cast<float>(f + i + k - fadeFrom + 1) / static_cast<float>(mFade);
            for (int c = 0; c < 2; ++c) {
                float &sample = mScratch[static_cast<size_t>((i + k) * 2 + c)];
                sample = sample * (1.0f - w) + (there ? there[k * 2 + c] * w : 0.0f);
            }
        }
        i += m;
    }
    contiguous = n;
    return mScratch.data();
}

PlaybackEngine::GuidedFrames::GuidedFrames() : mScratch(static_cast<size_t>(kScratchFrames) * 2) {}

const float *PlaybackEngine::GuidedFrames::at(int64_t frame, int64_t &contiguous) const {
    const float *backing = mBacking->at(frame, contiguous);
    // Past what is decoded of the Guide Vocal, the Backing Audio plays alone.
    if (mLevel <= 0.0f || frame >= mGuideDecoded) return backing;
    int64_t guideContiguous = 0;
    const float *guide = mGuide->at(frame, guideContiguous);
    const int64_t n = std::min({contiguous, guideContiguous, mGuideDecoded - frame, kScratchFrames});
    for (int64_t i = 0; i < n * 2; ++i) mScratch[static_cast<size_t>(i)] = backing[i] + guide[i] * mLevel;
    contiguous = n;
    return mScratch.data();
}

const StereoFrames &PlaybackEngine::LoadedSource::prepare(const Loaded &load, float guideLevel, const Loop &loop) {
    const StereoFrames *source = &load.audio;
    // The Guide Vocal joins the Backing Audio before the stretcher (#16, #18); the microphone never hears it.
    const int64_t guideDecoded = load.guide.decoded();
    if (guideDecoded > 0 && guideLevel > 0.0f) {
        mGuided.prepare(load.audio, load.guide, guideDecoded, guideLevel);
        source = &mGuided;
    }
    if (loop.end > 0) {
        mLooped.prepare(*source, loop.start, loop.end, loop.fade);
        source = &mLooped;
    }
    return *source;
}

PlaybackEngine::SwitchedFrames::SwitchedFrames() : mScratch(static_cast<size_t>(kScratchFrames) * 2) {}

const float *PlaybackEngine::SwitchedFrames::at(int64_t frame, int64_t &contiguous) const {
    const int64_t faded = frame - mFadeFrom;
    if (faded >= mFade || frame >= mBeforeReadable) return mAfter->at(frame, contiguous);
    const float *before = mBefore->at(frame, contiguous);
    contiguous = std::min(contiguous, mBeforeReadable - frame);
    if (faded < 0) {
        contiguous = std::min(contiguous, -faded);
        return before;
    }
    int64_t afterContiguous = 0;
    const float *after = mAfter->at(frame, afterContiguous);
    const int64_t n = std::min({contiguous, afterContiguous, mFade - faded, kScratchFrames});
    for (int64_t i = 0; i < n; ++i) {
        // Linear: the two have most of their sound in common.
        const float w = static_cast<float>(faded + i + 1) / static_cast<float>(mFade);
        for (int64_t k = i * 2; k < i * 2 + 2; ++k) mScratch[static_cast<size_t>(k)] = before[k] * (1.0f - w) + after[k] * w;
    }
    contiguous = n;
    return mScratch.data();
}

// ---------------------------------------------------------------------------------------------
// Loading
// ---------------------------------------------------------------------------------------------

PlaybackEngine::Loaded *PlaybackEngine::newLoadedLocked(int channels, int64_t estimatedFrames) {
    auto *load = new Loaded;
    load->id = ++mLastLoad;
    load->estimated = std::max<int64_t>(estimatedFrames, 0);
    // Generous table so appends never reallocate it (duration estimates of e.g. VBR MP3 can be off).
    const int64_t blocks = estimatedFrames > 0 ? estimatedFrames * 5 / 4 / kBlockFrames + 16 : kMaxBlocksWithoutEstimate;
    load->audio.begin(channels, static_cast<size_t>(blocks));
    return load;
}

int64_t PlaybackEngine::beginLoad(int channels, int sampleRate, int64_t estimatedFrames) {
    std::lock_guard<std::mutex> lock(mControlMutex);
    closeStreamLocked();  // the callback is guaranteed not to run past this point
    freeLoadedLocked();   // release the previous song before decoding the next
    std::vector<float>().swap(mTake);
    mTakeFrames.store(0);
    mTransport.store(Transport::Idle);
    mPosition.store(0);
    mSeekRequest.store(-1);
    Loaded *load = newLoadedLocked(channels, estimatedFrames);
    mCurrent.store(load);
    mSampleRate.store(sampleRate);
    applyPracticeLoopLocked();  // at this file's rate
    configureStretchLocked(sampleRate);
    // A Session keeps its streams running, now at the new file's rate.
    if (mSession) openSessionStreamsLocked();
    return load->id;
}

bool PlaybackEngine::appendLoad(int64_t load, const float *interleaved, int frames) {
    std::lock_guard<std::mutex> lock(mControlMutex);
    Loaded *loaded = findLocked(load);
    return loaded && loaded->audio.append(interleaved, frames);
}

void PlaybackEngine::endLoad(int64_t load) {
    std::lock_guard<std::mutex> lock(mControlMutex);
    Loaded *loaded = findLocked(load);
    if (!loaded) return;
    loaded->audio.end();
    LOGI("loaded %lld frames at %d Hz", static_cast<long long>(loaded->audio.decoded()), mSampleRate.load());
}

void PlaybackEngine::discardLoad(int64_t load) {
    std::lock_guard<std::mutex> lock(mControlMutex);
    const Loaded *current = mCurrent.load();
    if (load != 0 && (!current || current->id != load)) return;
    closeStreamLocked();
    freeLoadedLocked();
    std::vector<float>().swap(mTake);
    mTakeFrames.store(0);
    mTransport.store(Transport::Idle);
    mPosition.store(0);
}

int64_t PlaybackEngine::durationFrames() {
    std::lock_guard<std::mutex> lock(mControlMutex);
    const Loaded *load = audibleLocked();
    return load ? load->durationFrames() : 0;
}

int64_t PlaybackEngine::decodedFrames() {
    std::lock_guard<std::mutex> lock(mControlMutex);
    const Loaded *load = audibleLocked();
    return load ? load->audio.decoded() : 0;
}

int64_t PlaybackEngine::guideDecodedFrames() {
    std::lock_guard<std::mutex> lock(mControlMutex);
    const Loaded *load = audibleLocked();
    return load ? load->guide.decoded() : 0;
}

int64_t PlaybackEngine::audibleLoad() {
    std::lock_guard<std::mutex> lock(mControlMutex);
    const Loaded *load = audibleLocked();
    return load ? load->id : 0;
}

// ---------------------------------------------------------------------------------------------
// Switching the Backing Audio (#60)
// ---------------------------------------------------------------------------------------------

int64_t PlaybackEngine::beginSwitch(int channels, int sampleRate, int64_t estimatedFrames, bool withGuide) {
    std::lock_guard<std::mutex> lock(mControlMutex);
    if (mSwitch.load() != SwitchState::None || !mCurrent.load()) return 0;
    if (sampleRate != mSampleRate.load()) {
        LOGW("can't switch to Backing Audio at %d Hz from %d Hz", sampleRate, mSampleRate.load());
        return 0;
    }
    Loaded *next = newLoadedLocked(channels, estimatedFrames);
    next->withGuide = withGuide;
    mNext.store(next);
    mSwitch.store(SwitchState::Pending);
    return next->id;
}

bool PlaybackEngine::cancelPendingSwitchLocked() {
    SwitchState expected = SwitchState::Pending;
    if (!mSwitch.compare_exchange_strong(expected, SwitchState::None)) return false;
    awaitCallbackLocked();  // it may have been looking at how far it is
    delete mNext.exchange(nullptr);
    return true;
}

// The callback plays mNext alone: makes it the current one and frees the one before.
void PlaybackEngine::completeSwitchLocked() {
    Loaded *before = mCurrent.exchange(mNext.load());
    mSwitch.store(SwitchState::None);
    awaitCallbackLocked();
    mNext.store(nullptr);
    delete before;
}

PlaybackEngine::SwitchResult PlaybackEngine::finishSwitch(int64_t load) {
    std::lock_guard<std::mutex> lock(mControlMutex);
    const Loaded *next = mNext.load();
    if (!next || next->id != load) {
        const Loaded *current = mCurrent.load();
        return current && current->id == load ? SwitchResult::Switched : SwitchResult::Gone;
    }
    // Without a stream (it couldn't be opened), no callback changes over.
    if (!mHeadless && !mStream && mSwitch.load() != SwitchState::Done) {
        if (mSwitch.load() == SwitchState::Pending && !next->readyUpTo(mPosition.load() + mSampleRate.load())) return SwitchResult::Pending;
        mSwitch.store(SwitchState::Done);
    }
    if (mSwitch.load() != SwitchState::Done) return SwitchResult::Pending;
    completeSwitchLocked();
    return SwitchResult::Switched;
}

bool PlaybackEngine::cancelSwitch(int64_t load) {
    std::lock_guard<std::mutex> lock(mControlMutex);
    const Loaded *next = mNext.load();
    return next && next->id == load && cancelPendingSwitchLocked();
}

int64_t PlaybackEngine::switchFadeFrames() const {
    return std::max<int64_t>(mSampleRate.load(std::memory_order_relaxed) / kSwitchFadeDivisor, 1);
}

// Callback: moves a switch on before [numFrames] from [start] are played, and returns where it is for them.
// [loopEnd] is B of the Practice Loop if playback is before it, 0 otherwise.
PlaybackEngine::SwitchState PlaybackEngine::advanceSwitch(Transport transport, int64_t start, int32_t numFrames, bool seeked,
                                                     int transpose, int64_t loopEnd) {
    SwitchState state = mSwitch.load();
    if (state == SwitchState::Fading) {
        // After a jump or a stop there is nothing left to fade from.
        if (!seeked && transport == Transport::Playing) return state;
        mSwitch.store(SwitchState::Done);
        return SwitchState::Done;
    }
    // A Take is recorded and played over one Backing Audio (ADR 20).
    if (state != SwitchState::Pending || (transport != Transport::Playing && transport != Transport::Idle)) return state;
    const Loaded &next = *mNext.load();
    // The stretcher has read up to its lead ahead of the position: the fade starts there.
    const int64_t lead = mBacking.lead();
    const int64_t fadeEnd = start + lead + switchFadeFrames();
    // With a second in hand, so the decoder stays ahead, and the whole Practice Loop.
    const int64_t wanted = std::max(fadeEnd + mSampleRate.load(std::memory_order_relaxed), loopEnd);
    if (!next.readyUpTo(wanted)) return state;
    SwitchState to = SwitchState::Done;
    if (transport == Transport::Playing) {
        const auto holdsFade = [&](const Loaded &load) {
            const int64_t decoded = load.audio.decoded();
            return decoded >= fadeEnd || (loopEnd > 0 && loopEnd <= decoded);
        };
        const Loaded &current = *mCurrent.load();
        // Playback waits, silent, for the old one to be decoded.
        const bool starved = !current.audio.complete() &&
                             current.audio.decoded() < start + numFrames + (transpose != 0 ? lead : 0);
        if (holdsFade(current) && holdsFade(next)) {
            to = SwitchState::Fading;
        } else if (!starved) {
            return state;  // e.g. the last moments of the song: it changes over once they have played
        }
    }
    // The control thread may have cancelled it meanwhile.
    if (!mSwitch.compare_exchange_strong(state, to)) return state;
    mSwitchPlayed = 0;
    return to;
}

// Only while no callback can run (the stream is closed).
void PlaybackEngine::configureStretchLocked(int32_t sampleRate) {
    mEffects.configure(sampleRate);
    mLimiter.configure(sampleRate);
    const int32_t lead = mBacking.configure(sampleRate);
    LOGI("Transpose: stretcher at %d Hz, read-ahead %d frames", sampleRate, lead);
}

// ---------------------------------------------------------------------------------------------
// Transport
// ---------------------------------------------------------------------------------------------

void PlaybackEngine::enterIdleLocked() {
    mTransport.store(Transport::Idle);
    if (!mStream) return;  // no callback can be running
    mIdleAck.store(false);
    for (int i = 0; i < 100 && !mIdleAck.load(); ++i) {
        std::this_thread::sleep_for(std::chrono::milliseconds(2));
    }
    if (!mIdleAck.load()) LOGW("audio thread did not acknowledge Idle within 200 ms");
}

// [transpose] is used by recording and Take playback; plain playback follows mPlayTranspose.
bool PlaybackEngine::startTransportLocked(int64_t fromFrame, Transport transport, int transpose) {
    const Loaded *load = audibleLocked();
    if (!load || load->audio.decoded() <= 0) return false;
    const int64_t clamped = std::clamp<int64_t>(fromFrame, 0, load->durationFrames());
    mPosition.store(clamped);
    mSeekRequest.store(clamped);
    mTransportTranspose.store(std::clamp(transpose, -kMaxTranspose, kMaxTranspose));
    if (!mStream && !startStreamLocked()) return false;
    mTransport.store(transport, std::memory_order_release);
    return true;
}

bool PlaybackEngine::play() {
    std::lock_guard<std::mutex> lock(mControlMutex);
    enterIdleLocked();
    int64_t from = mPosition.load();
    const Loaded *load = audibleLocked();
    if (load && load->audio.complete() && from >= load->audio.decoded()) from = 0;  // replay from the start after the end
    return startTransportLocked(from, Transport::Playing, 0);
}

void PlaybackEngine::pause() {
    std::lock_guard<std::mutex> lock(mControlMutex);
    enterIdleLocked();
    if (!mSession) closeStreamLocked();  // plain playback: save battery while paused
}

void PlaybackEngine::setTranspose(int semitones) {
    mPlayTranspose.store(std::clamp(semitones, -kMaxTranspose, kMaxTranspose));
}

void PlaybackEngine::setPracticeLoop(int64_t startMs, int64_t endMs) {
    std::lock_guard<std::mutex> lock(mControlMutex);
    mLoopStartMs = startMs;
    mLoopEndMs = endMs;
    applyPracticeLoopLocked();
}

void PlaybackEngine::clearPracticeLoop() { setPracticeLoop(0, 0); }

void PlaybackEngine::applyPracticeLoopLocked() {
    const int64_t rate = mSampleRate.load();
    const int64_t start = mLoopStartMs * rate / 1000;
    const int64_t end = mLoopEndMs * rate / 1000;
    if (rate <= 0 || start < 0 || end <= start || end > UINT32_MAX) {
        mLoop.store(0);
        return;
    }
    mLoop.store(static_cast<int64_t>((static_cast<uint64_t>(start) << 32) | static_cast<uint64_t>(end)));
}

bool PlaybackEngine::practiceLoop(int64_t &start, int64_t &end) const {
    const auto packed = static_cast<uint64_t>(mLoop.load(std::memory_order_relaxed));
    if (packed == 0) return false;
    start = static_cast<int64_t>(packed >> 32);
    end = static_cast<int64_t>(packed & 0xffffffffu);
    return true;
}

void PlaybackEngine::seekTo(int64_t frame) {
    const int64_t clamped = std::clamp<int64_t>(frame, 0, durationFrames());
    // Position first: a callback that consumes the request then stores a later position.
    mPosition.store(clamped);
    mSeekRequest.store(clamped);
}

// ---------------------------------------------------------------------------------------------
// Streams
// ---------------------------------------------------------------------------------------------

bool PlaybackEngine::startStreamLocked() {
    if (mHeadless || mStream) return true;
    if (mSession) return openSessionStreamsLocked();
    oboe::AudioStreamBuilder builder;
    builder.setDirection(oboe::Direction::Output)
            // Plain playback: favour battery over latency.
            ->setPerformanceMode(oboe::PerformanceMode::None)
            ->setSharingMode(oboe::SharingMode::Shared)
            ->setFormat(oboe::AudioFormat::Float)
            ->setChannelCount(oboe::ChannelCount::Stereo)
            ->setSampleRate(mSampleRate.load())
            // Oboe resamples band-limited to the device rate.
            ->setSampleRateConversionQuality(oboe::SampleRateConversionQuality::High)
            ->setUsage(oboe::Usage::Media)
            ->setContentType(oboe::ContentType::Music)
            ->setDataCallback(this)
            ->setErrorCallback(this);
    oboe::Result result = builder.openStream(mStream);
    if (result == oboe::Result::OK) result = mStream->requestStart();
    if (result != oboe::Result::OK) {
        LOGE("could not start output: %s", oboe::convertToText(result));
        if (mStream) mStream->close();
        mStream.reset();
        return false;
    }
    return true;
}

// Session streams run as long as the Session is open, so recording and metering start at once
// and the input/output relation is settled when a Take begins (ADR 4).
//
// The output takes the normal path, like plain playback: devices apply their speaker processing
// (e.g. Dolby Atmos) only there, and the low-latency path sounds thin without it. Latency only
// matters for Monitoring, so only Monitoring takes the low-latency path; Takes are aligned by
// timestamps and the Latency Correction (ADR 16, #9).
bool PlaybackEngine::openSessionStreamsLocked() {
    closeStreamLocked();
    if (mHeadless) {
        // The test feeds the microphone (renderHeadless).
        if (mInputWanted) {
            mInputBuffer.assign(4096, 0.0f);
            mDropBuffer.assign(4096, 0.0f);
        }
        mInputOpen.store(mInputWanted);
        return true;
    }
    const int32_t rate = mSampleRate.load();
    if (rate <= 0) return false;  // nothing loaded yet; opened by the next load

    const bool lowLatency = mMonitoring.load();
    oboe::AudioStreamBuilder out;
    out.setDirection(oboe::Direction::Output)
            ->setPerformanceMode(lowLatency ? oboe::PerformanceMode::LowLatency : oboe::PerformanceMode::None)
            ->setSharingMode(lowLatency ? oboe::SharingMode::Exclusive : oboe::SharingMode::Shared)
            ->setFormat(oboe::AudioFormat::Float)
            ->setChannelCount(oboe::ChannelCount::Stereo)
            ->setSampleRate(rate)
            ->setSampleRateConversionQuality(oboe::SampleRateConversionQuality::High)
            ->setUsage(oboe::Usage::Media)
            ->setContentType(oboe::ContentType::Music)
            ->setDataCallback(this)
            ->setErrorCallback(this);
    oboe::Result result = out.openStream(mStream);
    if (result != oboe::Result::OK) {
        LOGE("could not open Session output: %s", oboe::convertToText(result));
        mStream.reset();
        return false;
    }
    if (mInputWanted) {
        oboe::AudioStreamBuilder in;
        in.setDirection(oboe::Direction::Input)
                ->setPerformanceMode(oboe::PerformanceMode::LowLatency)
                ->setSharingMode(oboe::SharingMode::Exclusive)
                ->setFormat(oboe::AudioFormat::Float)
                ->setChannelCount(oboe::ChannelCount::Mono)
                ->setSampleRate(rate)
                ->setSampleRateConversionQuality(oboe::SampleRateConversionQuality::High)
                ->setInputPreset(oboe::InputPreset::VoicePerformance)
                // Room for the backlog an output xrun leaves behind (see trackXRuns()).
                ->setBufferCapacityInFrames(mStream->getBufferCapacityInFrames() * 2)
                ->setErrorCallback(this);
        result = in.openStream(mInput);
        if (result != oboe::Result::OK) {
            LOGE("could not open microphone: %s", oboe::convertToText(result));
            mInput.reset();
        } else {
            const auto capacity = static_cast<size_t>(std::max(mStream->getBufferCapacityInFrames(), 4096));
            mInputBuffer.assign(capacity, 0.0f);
            mDropBuffer.assign(capacity, 0.0f);
            mDrainLeft = kDrainCallbacks;
            mCushion = false;
            if (mInput->requestStart() != oboe::Result::OK) {
                LOGE("could not start microphone");
                mInput->close();
                mInput.reset();
            }
        }
    }
    mInputOpen.store(mInput != nullptr);

    result = mStream->requestStart();
    if (result != oboe::Result::OK) {
        LOGE("could not start Session output: %s", oboe::convertToText(result));
        closeStreamLocked();
        return false;
    }
    LOGI("Session streams: rate=%d burst=%d buffer=%d excl=%d input=%d monitoring=%d", rate, mStream->getFramesPerBurst(),
         mStream->getBufferSizeInFrames(), mStream->getSharingMode() == oboe::SharingMode::Exclusive,
         mInput != nullptr, lowLatency);
    return true;
}

void PlaybackEngine::closeStreamLocked() {
    if (mStream) {
        mStream->stop();  // synchronous: no callback runs after this returns
        mStream->close();
        mStream.reset();
    }
    if (mInput) {
        mInput->stop();
        mInput->close();
        mInput.reset();
    }
    mInputOpen.store(false);
}

void PlaybackEngine::onErrorAfterClose(oboe::AudioStream *stream, oboe::Result error) {
    LOGW("stream error: %s", oboe::convertToText(error));
    std::lock_guard<std::mutex> lock(mControlMutex);
    // Input and output may both report; only react to the streams we currently own.
    if (stream != mStream.get() && stream != mInput.get()) return;
    // Oboe closed this stream; close the other one too. The transport stops (a recording ends
    // with what it captured), as media players pause on a route change.
    if (stream == mStream.get()) mStream.reset();
    if (stream == mInput.get()) mInput.reset();
    mTransport.store(Transport::Idle);
    closeStreamLocked();
    if (mSession) {
        // Headphones plugged in or out: reopen on the new route so the Session keeps working. Monitoring goes
        // off: the new route may be the speaker, and the user switches it on again where it's allowed (ADR 13).
        mMonitoring.store(false);
        openSessionStreamsLocked();
    }
}

int32_t PlaybackEngine::outputDeviceId() {
    std::lock_guard<std::mutex> lock(mControlMutex);
    return mStream ? mStream->getDeviceId() : 0;
}

int32_t PlaybackEngine::inputDeviceId() {
    std::lock_guard<std::mutex> lock(mControlMutex);
    return mInput ? mInput->getDeviceId() : 0;
}

// ---------------------------------------------------------------------------------------------
// Session
// ---------------------------------------------------------------------------------------------

void PlaybackEngine::setSessionMode(bool enabled) {
    std::lock_guard<std::mutex> lock(mControlMutex);
    if (enabled == mSession) return;
    enterIdleLocked();
    closeStreamLocked();
    mSession = enabled;
    mMonitoring.store(false);  // never on by itself (ADR 13)
    if (enabled) {
        openSessionStreamsLocked();
    } else {
        mInputWanted = false;
        mPlayTranspose.store(0);  // Transpose and the Practice Loop belong to the Session; plain playback is untouched
        mLoopStartMs = mLoopEndMs = 0;
        applyPracticeLoopLocked();
        std::vector<float>().swap(mTake);
        mTakeFrames.store(0);
    }
}

bool PlaybackEngine::enableInput() {
    std::lock_guard<std::mutex> lock(mControlMutex);
    if (!mSession) return false;
    if (hasInputLocked()) return true;
    enterIdleLocked();
    mInputWanted = true;
    // The microphone is read on the output callback: reopen both together.
    openSessionStreamsLocked();
    if (!hasInputLocked()) mInputWanted = false;  // e.g. no permission; try again on the next call
    return hasInputLocked();
}

bool PlaybackEngine::setMonitoring(bool enabled) {
    std::lock_guard<std::mutex> lock(mControlMutex);
    if (!mSession) return false;
    if (enabled == mMonitoring.load()) return enabled;
    enterIdleLocked();
    mMonitoring.store(enabled);
    // Reopen on the other output path (ADR 16). Monitoring needs the microphone: if either stream won't open on
    // the low-latency path, go back to the normal one with Monitoring off.
    const bool opened = openSessionStreamsLocked();
    if (enabled && (!opened || !hasInputLocked())) {
        mMonitoring.store(false);
        openSessionStreamsLocked();
    }
    return mMonitoring.load();
}

void PlaybackEngine::setMonitoringLevel(float level) { mMonitorLevel.store(std::clamp(level, 0.0f, 1.0f)); }

int64_t PlaybackEngine::reportedLatencyFrames() {
    std::lock_guard<std::mutex> lock(mControlMutex);
    return reportedLatencyFramesLocked();
}

void PlaybackEngine::setInputGain(float linear) { mInputGain.store(std::clamp(linear, 0.0f, 16.0f)); }

void PlaybackEngine::setReviewBackingGain(float linear) { mReviewBackingGain.store(std::clamp(linear, 0.0f, 1.0f)); }

void PlaybackEngine::setTakeGain(float linear) { mTakeGain.store(std::clamp(linear, 0.0f, 16.0f)); }

int64_t PlaybackEngine::reportedLatencyFramesLocked() {
    const int32_t rate = mSampleRate.load();
    if (!mStream || !mInput || rate <= 0) return 0;
    double ms = 0.0;
    auto outLat = mStream->calculateLatencyMillis();
    auto inLat = mInput->calculateLatencyMillis();
    ms += outLat ? outLat.value() : 1000.0 * mStream->getBufferSizeInFrames() / rate;
    ms += inLat ? inLat.value() : 1000.0 * mInput->getFramesPerBurst() / rate;
    return static_cast<int64_t>(ms * rate / 1000.0);
}

bool PlaybackEngine::startRecording(int64_t fromFrame, int transpose) {
    std::lock_guard<std::mutex> lock(mControlMutex);
    if (!mSession || !hasInputLocked() || (!mHeadless && !mStream)) return false;
    enterIdleLocked();
    const Loaded *load = audibleLocked();
    if (!load || load->audio.decoded() <= 0) return false;
    const int64_t from = std::clamp<int64_t>(fromFrame, 0, load->durationFrames());
    const int64_t remaining = std::max<int64_t>(load->durationFrames() - from, 0);
    mTake.assign(static_cast<size_t>(remaining + kTakeHeadroomSeconds * mSampleRate.load()), 0.0f);
    mTakeFrames.store(0);
    mTakeStart = from;
    mTakeLatency = reportedLatencyFramesLocked();
    auto xruns = mStream ? mStream->getXRunCount() : oboe::ResultWithValue<int32_t>(oboe::Result::ErrorNull);
    mLastOutXRuns = xruns ? xruns.value() : -1;
    mBacklogFloor = INT32_MAX;
    mXRunMeasureLeft = 0;
    mXRunCorrection.store(0);
    mTakeCursor = 0;
    mTakeDeficit = 0;
    mDeficitCallbacks = 0;
    return startTransportLocked(from, Transport::Recording, transpose);
}

void PlaybackEngine::stopRecording() {
    std::lock_guard<std::mutex> lock(mControlMutex);
    if (mTransport.load() == Transport::Recording) enterIdleLocked();
    if (mXRunCorrection.load() > 0) {
        LOGI("Take: corrected %lld frames after output xruns", static_cast<long long>(mXRunCorrection.load()));
    }
}

bool PlaybackEngine::playTake(int64_t alignmentFrames, int transpose) {
    std::lock_guard<std::mutex> lock(mControlMutex);
    enterIdleLocked();
    if (mTakeFrames.load() <= 0) return false;
    mTakeAlignment.store(alignmentFrames);
    return startTransportLocked(mTakeStart, Transport::PlayingTake, transpose);
}

void PlaybackEngine::clearTake() {
    std::lock_guard<std::mutex> lock(mControlMutex);
    const Transport t = mTransport.load();
    if (t == Transport::PlayingTake || t == Transport::Recording) enterIdleLocked();
    std::vector<float>().swap(mTake);
    mTakeFrames.store(0);
}

bool PlaybackEngine::beginTakeLoad(int64_t startFrame, int sampleRate, int64_t estimatedFrames) {
    std::lock_guard<std::mutex> lock(mControlMutex);
    const Transport t = mTransport.load();
    if (t == Transport::PlayingTake || t == Transport::Recording) enterIdleLocked();
    std::vector<float>().swap(mTake);
    mTakeFrames.store(0);
    if (sampleRate != mSampleRate.load()) {
        LOGW("Take at %d Hz does not match the Backing Audio at %d Hz", sampleRate, mSampleRate.load());
        return false;
    }
    mTakeStart = startFrame;
    mTake.reserve(static_cast<size_t>(std::max<int64_t>(estimatedFrames, 0)));
    return true;
}

void PlaybackEngine::appendTakeLoad(const float *interleaved, int frames, int channels) {
    std::lock_guard<std::mutex> lock(mControlMutex);
    // Only while idle with respect to the Take (see beginTakeLoad): the callback doesn't read it.
    const int ch = std::max(1, channels);
    for (int i = 0; i < frames; ++i) mTake.push_back(interleaved[i * ch]);
    mTakeFrames.store(static_cast<int64_t>(mTake.size()));
}

bool PlaybackEngine::writeTakeFlac(const std::string &path) {
    std::lock_guard<std::mutex> lock(mControlMutex);
    if (mTransport.load() == Transport::Recording) enterIdleLocked();
    const int64_t frames = mTakeFrames.load();
    if (frames <= 0) return false;
    FLAC__StreamEncoder *encoder = FLAC__stream_encoder_new();
    if (!encoder) return false;
    bool ok = FLAC__stream_encoder_set_channels(encoder, 1) &&
              FLAC__stream_encoder_set_bits_per_sample(encoder, kFlacBitsPerSample) &&
              FLAC__stream_encoder_set_sample_rate(encoder, static_cast<uint32_t>(mSampleRate.load())) &&
              FLAC__stream_encoder_set_compression_level(encoder, 5) &&
              FLAC__stream_encoder_set_total_samples_estimate(encoder, static_cast<FLAC__uint64>(frames));
    ok = ok && FLAC__stream_encoder_init_file(encoder, path.c_str(), nullptr, nullptr) ==
                       FLAC__STREAM_ENCODER_INIT_STATUS_OK;
    if (ok) {
        constexpr float scale = static_cast<float>((1 << (kFlacBitsPerSample - 1)) - 1);
        std::vector<FLAC__int32> chunk(kFlacChunkFrames);
        for (int64_t done = 0; ok && done < frames; done += kFlacChunkFrames) {
            const auto n = static_cast<uint32_t>(std::min<int64_t>(kFlacChunkFrames, frames - done));
            for (uint32_t i = 0; i < n; ++i) {
                const float v = std::clamp(mTake[static_cast<size_t>(done + i)], -1.0f, 1.0f);
                chunk[i] = static_cast<FLAC__int32>(std::lround(v * scale));
            }
            ok = FLAC__stream_encoder_process_interleaved(encoder, chunk.data(), n);
        }
    }
    // finish() also writes the final STREAMINFO; it must run even after an error to free state.
    ok = FLAC__stream_encoder_finish(encoder) && ok;
    if (!ok) LOGE("FLAC: %s", FLAC__stream_encoder_get_resolved_state_string(encoder));
    FLAC__stream_encoder_delete(encoder);
    return ok;
}

// ---------------------------------------------------------------------------------------------
// Mix Preview (#16)
// ---------------------------------------------------------------------------------------------

void PlaybackEngine::setVocalEffects(VocalEffects effects, int64_t tailFrames) {
    const int32_t bits = static_cast<int32_t>(effects.reverb) | (effects.compression ? 1 << 2 : 0) |
                         (effects.highPass ? 1 << 3 : 0);
    mTakeTail.store(std::max<int64_t>(tailFrames, 0));
    mEffectsBits.store(bits);
}

bool PlaybackEngine::beginGuideLoad(int64_t load, int channels, int sampleRate) {
    std::lock_guard<std::mutex> lock(mControlMutex);
    Loaded *loaded = findLocked(load);
    if (!loaded) return false;
    releaseGuideLocked(*loaded);
    if (sampleRate != mSampleRate.load()) {
        LOGW("Guide Vocal at %d Hz does not match the Backing Audio at %d Hz", sampleRate, mSampleRate.load());
        return false;
    }
    loaded->guide.begin(channels, loaded->audio.capacity());  // as long as the Backing Audio may be
    return true;
}

bool PlaybackEngine::appendGuideLoad(int64_t load, const float *interleaved, int frames) {
    std::lock_guard<std::mutex> lock(mControlMutex);
    Loaded *loaded = findLocked(load);
    return loaded && loaded->guide.append(interleaved, frames);
}

void PlaybackEngine::endGuideLoad(int64_t load) {
    std::lock_guard<std::mutex> lock(mControlMutex);
    if (Loaded *loaded = findLocked(load)) loaded->guide.end();
}

void PlaybackEngine::clearGuide() {
    std::lock_guard<std::mutex> lock(mControlMutex);
    if (Loaded *load = audibleLocked()) releaseGuideLocked(*load);
}

// ---------------------------------------------------------------------------------------------
// Audio callback
// ---------------------------------------------------------------------------------------------

int PlaybackEngine::readInput(int numFrames) {
    const auto capacity = static_cast<int32_t>(mInputBuffer.size());
    int n = 0;
    if (mHeadless) {
        if (!mInputOpen.load(std::memory_order_relaxed) || !mHeadlessIn) return 0;
        n = std::min({numFrames, mHeadlessInFrames, capacity});
        std::copy_n(mHeadlessIn, n, mInputBuffer.data());
    } else {
        n = readDeviceInput(numFrames, capacity);
    }
    if (n <= 0) return 0;
    const float gain = mInputGain.load(std::memory_order_relaxed);
    float peak = 0.0f;
    bool clipped = false;
    for (int i = 0; i < n; ++i) {
        float &sample = mInputBuffer[static_cast<size_t>(i)];
        // Clipping at the converter can't be undone by a lower gain, so check before and after.
        clipped = clipped || std::fabs(sample) >= kClipLevel;
        sample *= gain;
        peak = std::max(peak, std::fabs(sample));
    }
    if (clipped || peak >= kClipLevel) mClipCount.fetch_add(1, std::memory_order_relaxed);
    mInputPeak.store(std::max(peak, mInputPeak.load(std::memory_order_relaxed) * 0.9f), std::memory_order_relaxed);
    return n;
}

int PlaybackEngine::readDeviceInput(int numFrames, int32_t capacity) {
    if (!mInput) return 0;
    if (mDrainLeft > 0) {
        // Right after (re)starting, the input holds stale frames: empty it so it starts in step.
        for (int i = 0; i < 64; ++i) {
            auto r = mInput->read(mInputBuffer.data(), capacity, 0);
            if (!r || r.value() <= 0) break;
        }
        if (--mDrainLeft == 0) mCushion = true;
        return 0;
    }
    if (mCushion) {
        // Like Oboe's FullDuplexStream: let one burst of input build up before reading.
        mCushion = false;
        return 0;
    }
    auto r = mInput->read(mInputBuffer.data(), std::min(numFrames, capacity), 0);
    return r ? r.value() : 0;
}

// Monitoring (#9): the dry microphone on both channels, untransposed. Only the output gets it: the Take is
// the microphone alone.
void PlaybackEngine::monitorInput(float *out, int numFrames, int numIn) {
    if (numIn <= 0 || !mMonitoring.load(std::memory_order_relaxed)) return;
    const float level = mMonitorLevel.load(std::memory_order_relaxed);
    // The newest frames, when late input was caught up on as well.
    const int n = std::min(numIn, numFrames);
    const float *in = mInputBuffer.data() + (numIn - n);
    for (int i = 0; i < n; ++i) {
        out[i * 2] += in[i] * level;
        out[i * 2 + 1] += in[i] * level;
    }
}

// ADR 13: an output xrun (underrun) shifts everything played later by the frames lost, while
// the microphone keeps running, so the rest of the Take would be late by that much. The lost
// frames show up as extra input backlog: measure it for a few callbacks after the xrun and drop
// that many input frames, so the microphone is back in step with what the singer hears.
void PlaybackEngine::trackXRuns() {
    auto available = mInput->getAvailableFrames();
    if (!available) return;
    const int32_t backlog = available.value();
    auto xruns = mStream->getXRunCount();
    const int32_t count = xruns ? xruns.value() : -1;

    if (mXRunMeasureLeft > 0) {
        mXRunBacklogMin = std::min(mXRunBacklogMin, backlog);
        if (--mXRunMeasureLeft > 0) return;
        int32_t excess = mXRunBacklogMin - (mBacklogFloor == INT32_MAX ? 0 : mBacklogFloor);
        while (excess > 0) {
            auto r = mInput->read(mDropBuffer.data(), std::min<int32_t>(excess, static_cast<int32_t>(mDropBuffer.size())), 0);
            if (!r || r.value() <= 0) break;
            excess -= r.value();
            mXRunCorrection.fetch_add(r.value(), std::memory_order_relaxed);
        }
        mLastOutXRuns = count;  // xruns during the window are covered by this measurement
        return;
    }
    if (count >= 0 && mLastOutXRuns >= 0 && count > mLastOutXRuns) {
        mXRunMeasureLeft = kXRunMeasureCallbacks;
        mXRunBacklogMin = backlog;
        return;
    }
    mLastOutXRuns = count;
    mBacklogFloor = std::min(mBacklogFloor, backlog);
}

void PlaybackEngine::renderHeadless(float *out, int32_t frames, const float *in, int32_t inFrames) {
    if (!mHeadless) return;
    mHeadlessIn = in;
    mHeadlessInFrames = inFrames;
    onAudioReady(nullptr, out, frames);
    mHeadlessIn = nullptr;
    mHeadlessInFrames = 0;
}

oboe::DataCallbackResult PlaybackEngine::onAudioReady(oboe::AudioStream *, void *audioData, int32_t numFrames) {
    runCallback(static_cast<float *>(audioData), numFrames);
    mCallbacks.fetch_add(1);
    return oboe::DataCallbackResult::Continue;
}

void PlaybackEngine::runCallback(float *out, int32_t numFrames) {
    const Transport transport = mTransport.load(std::memory_order_acquire);
    // While recording, also catch up on input that arrived late in earlier callbacks.
    const int64_t want = numFrames + (transport == Transport::Recording ? mTakeDeficit : 0);
    const int numIn = readInput(static_cast<int>(std::min<int64_t>(want, INT32_MAX)));
    std::fill(out, out + static_cast<size_t>(numFrames) * 2, 0.0f);

    if (transport == Transport::Idle) {
        advanceSwitch(transport, mPosition.load(std::memory_order_relaxed), numFrames, false, 0, 0);
        // Heard while paused too, to set its level.
        monitorInput(out, numFrames, numIn);
        clipOutput(out, numFrames);
        mIdleAck.store(true, std::memory_order_release);
        return;
    }

    const int64_t seek = mSeekRequest.exchange(-1);
    const int64_t start = seek >= 0 ? seek : mPosition.load(std::memory_order_relaxed);
    // Plain playback follows the Transpose control live; a Take keeps the one it started with.
    const int transpose = transport == Transport::Playing ? mPlayTranspose.load(std::memory_order_relaxed)
                                                          : mTransportTranspose.load(std::memory_order_relaxed);
    // The Practice Loop: free playback before B goes on at A (#18).
    Loop loop;
    const bool beforeLoopEnd = transport == Transport::Playing && practiceLoop(loop.start, loop.end) && start < loop.end;
    const SwitchState switching = advanceSwitch(transport, start, numFrames, seek >= 0, transpose, beforeLoopEnd ? loop.end : 0);
    const Loaded &current = *mCurrent.load();
    const Loaded &load = switching == SwitchState::Fading || switching == SwitchState::Done ? *mNext.load() : current;
    // Completion first: if it is set, the decoded count read after it is final (see DecodedFrames).
    const bool complete = load.audio.complete();
    const int64_t decoded = load.audio.decoded();
    const int64_t currentDecoded = current.audio.decoded();
    // While changing over, both must hold all of it.
    const bool looping = beforeLoopEnd && loop.end <= decoded && (switching != SwitchState::Fading || loop.end <= currentDecoded);
    if (looping) {
        loop.fade = std::max<int64_t>(std::min<int64_t>(mSampleRate.load(std::memory_order_relaxed) / kLoopFadeDivisor,
                                                        (loop.end - loop.start) / 2), 1);
    } else {
        loop = Loop{};
    }
    const float guideLevel = mGuideLevel.load(std::memory_order_relaxed);
    const StereoFrames *source = &mSource.prepare(load, guideLevel, loop);
    if (switching == SwitchState::Fading) {
        mSwitched.prepare(mFadingSource.prepare(current, guideLevel, loop), *source, looping ? kLoopedReadable : currentDecoded,
                          start - mSwitchPlayed + mBacking.lead(), switchFadeFrames());
        source = &mSwitched;
    }
    const int32_t written = mBacking.render(*source, start, looping ? kLoopedReadable : decoded, complete || looping,
                                            seek >= 0, transpose, out, numFrames);
    if (switching == SwitchState::Fading) {
        mSwitchPlayed += written;
        if (mSwitchPlayed >= mBacking.lead() + switchFadeFrames()) mSwitch.store(SwitchState::Done);
    }
    int64_t pos = start + written;
    if (looping && pos >= loop.end) pos = loop.start + (pos - loop.start) % (loop.end - loop.start);
    bool finished = !looping && complete && pos >= decoded;

    if (transport == Transport::Recording) {
        // Sample i is what came in while timeline frame mTakeStart + i went out. Input is written
        // contiguously but never ahead of the output: frames read while the output waits for
        // decoding are dropped, since the singer heard nothing new.
        const auto capacity = static_cast<int64_t>(mTake.size());
        const int64_t outputCursor = std::min<int64_t>(pos - mTakeStart, capacity);
        const int64_t n = std::min<int64_t>(numIn, outputCursor - mTakeCursor);
        if (mTakeCursor >= 0 && n > 0) {
            std::copy_n(mInputBuffer.data(), static_cast<size_t>(n), mTake.begin() + mTakeCursor);
            mTakeCursor += n;
        }
        // Input short of the output arrived late (read it next time), unless it stays missing:
        // then it was lost, and the Take gets a silent gap instead of shifting earlier.
        mTakeDeficit = std::max<int64_t>(outputCursor - mTakeCursor, 0);
        mDeficitCallbacks = mTakeDeficit > 0 ? mDeficitCallbacks + 1 : 0;
        if (mDeficitCallbacks > kLostInputCallbacks) {
            mTakeCursor = outputCursor;
            mTakeDeficit = 0;
            mDeficitCallbacks = 0;
        }
        if (mTakeCursor > mTakeFrames.load(std::memory_order_relaxed)) {
            mTakeFrames.store(mTakeCursor, std::memory_order_relaxed);
        }
        if (outputCursor >= capacity) finished = true;
        if (mInput) trackXRuns();
    } else if (transport == Transport::PlayingTake) {
        const int64_t takeFrames = mTakeFrames.load(std::memory_order_relaxed);
        const int64_t align = mTakeAlignment.load(std::memory_order_relaxed);
        // Review Balance: the Backing Audio plays quieter, so the voice can be judged. A Mix Preview
        // sets its own levels; the Offline Render mixes the same way.
        // A Mix Preview's Vocal Effects, from a fresh state when the Take starts, like the Offline Render.
        const int32_t bits = mEffectsBits.load(std::memory_order_relaxed);
        const VocalEffects effects{static_cast<Reverb>(bits & 3), (bits & (1 << 2)) != 0, (bits & (1 << 3)) != 0};
        if (seek >= 0) {
            mEffects.reset();
            mLimiter.reset();
        }
        if (effects != mEffects.effects()) mEffects.set(effects);
        mixTake(out, numFrames, start, mTakeStart, align, mTake.data(), takeFrames,
                mReviewBackingGain.load(std::memory_order_relaxed), mTakeGain.load(std::memory_order_relaxed), &mEffects);
        // As the Offline Render limits a Mix (#44); it lags by mLimiter.latency(), under 2 ms.
        mLimiter.process(out, numFrames);
        pos = start + numFrames;  // the Take may run on past the decoded Backing Audio
        // With a reverb, it runs on for the tail.
        if (pos - mTakeStart + align >= takeFrames + mTakeTail.load(std::memory_order_relaxed)) finished = true;
    }

    // While a Take plays, the singer listens to it, not to themselves.
    if (transport != Transport::PlayingTake) monitorInput(out, numFrames, numIn);
    clipOutput(out, numFrames);
    // A seek that arrived while this callback ran wins over our position.
    if (mSeekRequest.load(std::memory_order_relaxed) < 0) mPosition.store(pos, std::memory_order_relaxed);
    if (finished) {
        // Reached the end; plain playback's stream is stopped by Kotlin, a Session's keeps running.
        Transport expected = transport;
        mTransport.compare_exchange_strong(expected, Transport::Idle);
    }
}

}  // namespace meavox
