package com.h33ted.legacylyrion;

/**
 * Track changes the way LMS expects a player to do them, so one track runs into the next without a gap.
 *
 * LMS only sends the next track early if the player says it has finished decoding the current one (STMd)
 * well before it has finished playing it. A stream that then arrives is the next track, not a replacement:
 * it is fetched and prepared while the current one plays out, and takes over the moment that ends. A stream
 * that arrives before STMd is a skip and replaces the current one, as does one after a flush. This is the same
 * choreography as squeezelite and the LyrionJS web player.
 *
 * Platform-free on purpose: the Android specifics (MediaPlayer, handlers, the audio effect session) are
 * behind {@link Stream} and {@link Host}. Every method is called on the main thread, except elapsedMs().
 */
final class Playback {
    /** How long before a track's end LMS is told the decoder is done: time to fetch the next one. LyrionJS uses 10 s too. */
    static final int LEAD_MS = 10000;
    private static final long TICK_MS = 500;
    private static final long PREPARE_WATCH_MS = 12000;

    /** One stream, being prepared or playing (a MediaPlayer in the app). Its methods must not throw. */
    interface Stream {
        void start();

        void pause();

        boolean isPlaying();

        void setVolume(float v);

        /** Milliseconds into the track, or -1 when not known. */
        int position();

        /** Length of the track in milliseconds, or <= 0 when not known (a stream of unknown length). */
        int duration();

        /** Stops and frees it. */
        void release();
    }

    interface Host {
        /**
         * Begins opening a stream; the host calls prepared()/completed()/failed() for it later. {@code next}
         * means it is the track after the one playing. Throws if the stream cannot even be set up.
         */
        Stream open(String url, String login, boolean next, float gain) throws Exception;

        /** Lets the platform start {@code next} itself the instant {@code current} ends, where it can (Android 4.1+). */
        void chain(Stream current, Stream next);

        /** Every stream is gone: free what they share (the audio effect session). */
        void idle();

        /** A STAT event for LMS ("STMs", "STMd", ...). */
        void stat(String code);

        void status(String text);

        void log(String text);

        long now();

        void later(Runnable r, long delayMs);

        void cancelLater(Runnable r);
    }

    private final Host host;
    private volatile Stream cur;       // the track that is playing (or loading); read by elapsedMs() from another thread
    private Stream next;               // the track after it, being fetched or ready
    private boolean curPrepared, curAuto, curStarted, curDone, curEnded, nextReady;
    private long endedAt;
    private static final float DUCK_LEVEL = 0.2f;
    private static final long DUCK_DOWN_MS = 200L;
    private static final long DUCK_UP_MS = 350L;
    private static final long DUCK_FRAME_MS = 16L;

    private float gain = 1.0f;
    private boolean muted;
    private Stream spared;             // the stream that was audibly playing when the mute began: it is not the wrong track
    private float duckGain = 1.0f;
    private float duckStartGain = 1.0f;
    private float duckTargetGain = 1.0f;
    private long duckStartedAt;
    private long duckDurationMs;
    private boolean duckTransitioning;

    private final Runnable duckTask = new Runnable() {
        @Override
        public void run() {
            updateDuck();
        }
    };

    private final Runnable tickTask = new Runnable() {
        @Override
        public void run() {
            tick();
        }
    };

    Playback(Host host) {
        this.host = host;
    }

    /** strm 's': a stream to play. */
    void start(String url, String login, boolean autoStart) {
        if (cur != null && curStarted && curDone && !curEnded && autoStart) {
            prefetch(url, login);
            return;
        }
        releaseAll();
        curAuto = autoStart;
        endedAt = 0;
        host.log("stream URL " + url);
        host.stat("STMc");
        host.status("SLIMPROTO BUFFERING STREAM...");
        try {
            final Stream s = host.open(url, login, false, level());
            cur = s;
            host.later(new Runnable() {
                @Override
                public void run() {
                    if (cur == s && !curPrepared) host.log("still not prepared after 12 s");
                }
            }, PREPARE_WATCH_MS);
            scheduleTick();
        } catch (Exception e) {
            host.log("stream setup failed: " + e);
            host.stat("STMn");
            host.status("SLIMPROTO STREAM ERROR");
        }
    }

    /** The next track, while the current one is still playing out. */
    private void prefetch(String url, String login) {
        dropNext();
        host.log("gapless: fetching the next track while this one plays out: " + url);
        host.stat("STMc");
        try {
            next = host.open(url, login, true, level());
        } catch (Exception e) {
            host.log("next stream setup failed: " + e);
            host.stat("STMn");
        }
    }

    void prepared(Stream s) {
        if (s == cur) {
            curPrepared = true;
            host.log("prepared, autostart=" + curAuto);
            int len = s.duration();   // gapless needs to know where the end is
            host.log("track length " + (len > 0 ? len + " ms" : "unknown: the next track will not be joined early"));
            host.stat("STMh");
            host.stat("STMl");
            if (curAuto) {
                s.start();
                curStarted = true;
                host.stat("STMs");
                host.status("SLIMPROTO STREAMING AUDIO");
            } else {
                host.status("SLIMPROTO BUFFERED, WAITING");
            }
        } else if (s == next) {
            nextReady = true;
            host.log("gapless: the next track is ready");
            if (cur == null || curEnded) {
                promote();   // the current one ended while this one was still loading
            } else {
                host.chain(cur, next);
            }
        }
    }

    void completed(Stream s) {
        host.log("playback completed");
        if (s != cur) return;
        curEnded = true;
        endedAt = host.now();
        if (next != null) {
            if (nextReady) {
                promote();
            } else {
                host.log("gapless: the next track is not ready yet");   // prepared() carries on from here
            }
            return;
        }
        if (!curDone) {
            curDone = true;
            host.stat("STMd");
        }
        host.stat("STMu");
    }

    void failed(Stream s, int what, int extra) {
        host.log("MediaPlayer error what=" + what + " extra=" + extra);
        if (s == next) {   // the next track can't be played: tell LMS, keep the current one going
            dropNext();
            host.stat("STMn");
            return;
        }
        host.stat("STMn");
        host.status("SLIMPROTO DECODER ERROR (" + what + ")");
    }

    /** strm 'p'. */
    void pause() {
        Stream c = cur;
        if (c != null) {
            if (c.isPlaying()) c.pause();
            host.stat("STMp");
            host.status("SLIMPROTO PAUSED");
        }
    }

    /** strm 'u'. */
    void unpause() {
        Stream c = cur;
        if (c != null) {
            c.start();
            host.stat("STMr");
            if (!curStarted) {
                curStarted = true;
                host.stat("STMs");
            }
            host.status("SLIMPROTO STREAMING AUDIO");
        }
    }

    /** strm 'q' / 'f'. */
    void flush() {
        releaseAll();
        host.stat("STMf");
    }

    void volume(float g) {
        gain = g;
        applyLevel();
    }

    /**
     * Silences the output without touching the server's idea of the volume (or of what is playing): streams
     * keep running and any that start while muted start silent. {@link ResumeSync} uses it to keep the wrong
     * track from being heard while it works out what the new server should be playing.
     *
     * What is already playing when the mute begins is left alone, and plays on until a stream replaces it: when
     * the connection to a server was lost with the rest of the track in the phone's buffer, that is the right
     * music, and silencing it would only add to the gap before the new stream is ready.
     */
    void mute(boolean on) {
        if (!on) {
            spared = null;
        } else if (!muted) {   // only at the start: a stream that began while muted must stay silent
            Stream c = cur;
            spared = c != null && curStarted && c.isPlaying() ? c : null;
        }
        muted = on;
        applyLevel();
    }

    /**
     * Applies or removes a temporary audio-focus duck. This is deliberately independent of the
     * server volume and ResumeSync mute state, so both continue to work while ducked.
     * All calls are made on the main thread through SlimProtoService.setPlaybackDucked().
     */
    void setDucked(boolean ducked) {
        long now = duckNow();
        updateDuckGain(now);
        host.cancelLater(duckTask);

        float target = ducked ? DUCK_LEVEL : 1.0f;
        if (Math.abs(target - duckGain) < 0.0001f) {
            duckGain = target;
            duckTransitioning = false;
            applyLevel();
            return;
        }

        duckStartGain = duckGain;
        duckTargetGain = target;
        duckStartedAt = now;
        duckDurationMs = ducked ? DUCK_DOWN_MS : DUCK_UP_MS;
        duckTransitioning = true;
        applyLevel();
        host.later(duckTask, DUCK_FRAME_MS);
    }

    private void updateDuck() {
        updateDuckGain(duckNow());
        applyLevel();
        if (duckTransitioning) host.later(duckTask, DUCK_FRAME_MS);
    }

    private long duckNow() {
        return System.nanoTime() / 1000000L;
    }

    private void updateDuckGain(long now) {
        if (!duckTransitioning) return;

        float t = (now - duckStartedAt) / (float) duckDurationMs;
        if (t >= 1.0f) {
            duckGain = duckTargetGain;
            duckTransitioning = false;
            return;
        }
        if (t <= 0.0f) {
            duckGain = duckStartGain;
            return;
        }

        // Smoothstep: zero slope at both ends of the transition.
        float eased = t * t * (3.0f - 2.0f * t);
        duckGain = duckStartGain + (duckTargetGain - duckStartGain) * eased;
    }

    private float level() {
        return (muted ? 0.0f : gain) * duckGain;
    }

    /** The level of one stream: a spared one is not muted, but it is still ducked like every other. */
    private float levelOf(Stream s) {
        return s == spared ? gain * duckGain : level();
    }

    private void applyLevel() {
        Stream c = cur, n = next;
        if (c != null) c.setVolume(levelOf(c));
        if (n != null) n.setVolume(levelOf(n));
    }

    /** For STAT, from any thread: how far into the current track, 0 when nothing is playing. */
    int elapsedMs() {
        Stream c = cur;
        if (c == null) return 0;
        return c.isPlaying() ? Math.max(0, c.position()) : 0;
    }

    /**
     * For {@link ResumeSync}, from any thread: how far into the stream that is on the go the phone has really
     * played, or -1 when nothing is audibly playing. Unlike {@link #elapsedMs()} it tells "not playing" from
     * "at the start", and it keeps counting from the buffer while the connection to the server is down.
     */
    long playheadMs() {
        Stream c = cur;
        if (c == null || !c.isPlaying()) return -1;
        int p = c.position();
        return p < 0 ? -1 : p;
    }

    /** Stops everything (a flush, a skip, the service going away). */
    void releaseAll() {
        host.cancelLater(tickTask);
        Stream a = cur, b = next;
        cur = null;
        next = null;
        spared = null;
        curPrepared = curStarted = curDone = curEnded = nextReady = false;
        if (a != null || b != null) host.idle();
        if (a != null) a.release();
        if (b != null) b.release();
    }

    // ---------------------------------------------------------------------------------------------

    /** The next track takes over: it is already playing if the platform chained it, and is started otherwise. */
    private void promote() {
        Stream old = cur, n = next;
        next = null;
        nextReady = false;
        cur = n;
        curPrepared = curAuto = curStarted = true;
        curDone = curEnded = false;
        n.start();
        long gap = endedAt > 0 ? host.now() - endedAt : -1;
        host.log("gapless: carried on into the next track" + (gap >= 0 ? " (" + gap + " ms after the last one ended)" : ""));
        endedAt = 0;
        host.stat("STMs");
        host.status("SLIMPROTO STREAMING AUDIO");
        if (old != null) old.release();   // not releaseAll(): the effect session carries on
        scheduleTick();
    }

    private void dropNext() {
        Stream n = next;
        next = null;
        nextReady = false;
        if (n != null) n.release();
    }

    private void scheduleTick() {
        host.cancelLater(tickTask);
        host.later(tickTask, TICK_MS);
    }

    /** Watches the playing track and tells LMS the decoder is done once the end is near. */
    private void tick() {
        Stream c = cur;
        if (c == null) return;
        if (curStarted && !curDone && !curEnded) {
            int dur = c.duration();
            int pos = c.position();
            if (dur > 0 && pos >= 0 && dur - pos <= LEAD_MS) {
                curDone = true;
                host.log("gapless: " + (dur - pos) + " ms left, telling LMS the decoder is done");
                host.stat("STMd");
            }
        }
        if (!curEnded || next != null) host.later(tickTask, TICK_MS);
    }
}
