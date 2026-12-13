package com.h33ted.legacylyrion;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.widget.Toast;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.HashMap;
import java.util.Iterator;
import java.util.Locale;
import java.util.Map;

/**
 * Picks the music up where it was when the phone has to move to another server.
 *
 * The same Lyrion server is often saved twice under different addresses (its LAN address, and the one
 * behind a reverse proxy). Moving from one to the other, the player this phone controlled and the player
 * it controls on the other address are not the same player to Lyrion: with the LyrionJS bridge the phone
 * even has another player ID (see {@link BridgeLink#mac}). The player we were using stays on the server,
 * playlist and all, but it is not connected any more.
 *
 * So after a server is chosen, if the player we were controlling is known to the new server too (it is
 * the same Lyrion behind both addresses), the player of the new server is synced to it, which makes the
 * old player's playlist the new player's. A player that is gone then leaves the group again, exactly as
 * Squeezer moves a playlist between players (sync, then unsync the old one): left in the group, the new
 * player would be a slave of a master that is offline, and Lyrion does not stream to such a slave. With the
 * new player on its own, and the old player unable to stream, the old player's current track is restarted
 * on it at the position it had when the connection was cut. A player that is still playing (a speaker we
 * were only controlling) is just joined, as any sync does, and stays in the group.
 *
 * Everything here goes through Lyrion's JSON-RPC, which is the same whichever way the phone connects as a
 * player (its own SlimProto connection or the LyrionJS bridge) and whichever way the old player did.
 *
 * The new player is likely to start playing whatever it had last time it was on that server, the moment
 * it connects. So from the moment a server is chosen until the decision is carried out (or turns out to be
 * "leave it alone"), the new player is <em>held</em>: the phone's output is muted, and status polls for that
 * player wait, so the wrong track is neither heard nor shown. The decision itself is taken at once, from
 * what the server says about the old player, without waiting for the new player to connect.
 *
 * <h3>Doing it by itself</h3>
 * {@link ServerWatch} does not wait to be asked: the moment the server in use is lost and another saved server
 * can be reached, it calls {@link #handOff}, which looks at that server first (is the old player known there,
 * does the session on it look like the one we were playing) and only then moves the phone over. How the music
 * is picked up depends on what Lyrion says about the old player:
 * <ul>
 * <li><b>Still alive</b> as far as Lyrion knows (a speaker we were controlling, or the phone itself before
 * Lyrion has noticed it left): the same two steps Squeezer uses to move a playlist between players, the new
 * player is synced to the old one and the old one then leaves the group. Lyrion itself starts the new player
 * at the old one's current position, so no position of ours is involved. A speaker that is still playing is
 * only joined, as in the manual case.</li>
 * <li><b>Gone</b>: the track is restarted where the old player was. When that player is this phone, how far it
 * has played since the server was last heard from is known exactly ({@link Playhead}): the connection often
 * breaks while the rest of the track is already in the phone's buffer, so the music was still playing for
 * some seconds after the loss, and the clock alone would put the restart in the wrong place.</li>
 * </ul>
 * If no saved server can take the session over, nothing is switched and {@link ServerWatch} says so.
 */
final class ResumeSync {
    /** How long a position we saw stays usable: the last status before a loss, or a loss before a choice. */
    private static final long LIVE_MAX_MS = 5 * 60 * 1000;
    private static final long FROZEN_MAX_MS = 30 * 60 * 1000;

    private ResumeSync() {}

    interface Clock {
        long now();
    }

    /** Milliseconds that keep counting while the phone sleeps. Replaceable for tests only. */
    static Clock clock = new Clock() {
        @Override
        public long now() {
            return SystemClock.elapsedRealtime();
        }
    };

    static long now() {
        return clock.now();
    }

    // ------------------------------------------------------------------ what the player was doing

    /** What one player was doing on one server, as last seen. Immutable. */
    static final class Snapshot {
        final String key;            // the server, as Auth.addressKey writes it
        final String player;
        final boolean playing;
        final boolean frozen;        // true once the connection was lost: the position no longer advances
        final int index, tracks;     // current playlist index (-1 if none) and playlist length
        final double elapsed, duration;   // seconds; elapsed is what it was at 'at'
        final long at;
        // The figures of the status reply itself, kept as they were through freezing: with the phone's own
        // playhead (ms into the stream it was playing, -1 if this is not the phone or it was not playing) they
        // tell how far the music has really gone since, whatever the clock says.
        final double polledElapsed;
        final long polledAt, local;

        Snapshot(String key, String player, boolean playing, boolean frozen, int index, int tracks,
                 double elapsed, double duration, long at, double polledElapsed, long polledAt, long local) {
            this.key = key;
            this.player = player;
            this.playing = playing;
            this.frozen = frozen;
            this.index = index;
            this.tracks = tracks;
            this.elapsed = elapsed;
            this.duration = duration;
            this.at = at;
            this.polledElapsed = polledElapsed;
            this.polledAt = polledAt;
            this.local = local;
        }

        /** The same, stopped at the moment {@code when}: the position it had by then if it was playing. */
        Snapshot frozenAt(long when) {
            double e = elapsed;
            if (playing && when > at) e += (when - at) / 1000.0;
            if (duration > 0) e = Math.min(e, duration);
            return new Snapshot(key, player, playing, true, index, tracks, e, duration, when, polledElapsed, polledAt, local);
        }

        /**
         * Where the music is by now, in seconds, going by how far the phone's own player has played since this
         * was seen ({@code localNow}, ms into its stream); -1 if that can't be told. It can't when the phone was
         * not playing, or not playing then, or has moved on to another stream (its counter starts over), or the
         * counter says more than the clock allows.
         */
        double carriedTo(long localNow, long now) {
            if (!playing || local < 0 || localNow < 0) return -1;
            long d = localNow - local;
            if (d < -1000) return -1;                      // another track: the counter started over
            if (d > (now - polledAt) + 1000) return -1;    // more than the time that passed
            double e = polledElapsed + Math.max(0, d) / 1000.0;
            return duration > 0 ? Math.min(e, duration) : e;
        }
    }

    /** How far this phone's own player has played into its stream, as the service that plays the audio sees it. */
    interface Playhead {
        /** Milliseconds into the stream the phone is playing for this player ID, or -1 (not this phone, or not playing). */
        long ms(String player);
    }

    private static volatile Playhead playhead;

    /** The service that plays the phone's audio. */
    static void setPlayhead(Playhead p) {
        playhead = p;
    }

    static long localPlayhead(String player) {
        Playhead p = playhead;
        if (p == null) return -1;
        try {
            return p.ms(player);
        } catch (RuntimeException e) {
            return -1;
        }
    }

    private static final Map<String, Snapshot> SEEN = new HashMap<String, Snapshot>();

    private static String slot(String key, String player) {
        return key + "|" + player.toLowerCase(Locale.US);
    }

    /**
     * Called with every answer to a request: remembers what a status reply says. The controlled player is
     * polled all the time, so this is current to a few seconds, and is all that is left to go on once the
     * server stops answering.
     */
    static void observe(String address, String player, JSONArray cmd, JSONObject status) {
        if (status == null || player == null || player.length() == 0 || cmd == null) return;
        if (!"status".equals(cmd.optString(0)) || !status.has("mode")) return;
        String key = Auth.addressKey(address);
        boolean playing = "play".equals(status.optString("mode"));
        long t = now();
        double time = Math.max(0, status.optDouble("time", 0));
        Snapshot s = new Snapshot(key, player, playing, false,
                status.has("playlist_cur_index") ? status.optInt("playlist_cur_index", -1) : -1,
                status.optInt("playlist_tracks", 0),
                time, Math.max(0, status.optDouble("duration", 0)), t,
                time, t, playing ? localPlayhead(player) : -1);
        synchronized (SEEN) {
            if (SEEN.size() > 16) SEEN.clear();
            SEEN.put(slot(key, player), s);
        }
    }

    /**
     * The connection to this server was lost at {@code when}: what its players were doing stops there, so
     * their positions don't keep advancing while the user picks another server.
     */
    static void freeze(String address, long when) {
        String key = Auth.addressKey(address);
        synchronized (SEEN) {
            for (Iterator<Map.Entry<String, Snapshot>> it = SEEN.entrySet().iterator(); it.hasNext(); ) {
                Map.Entry<String, Snapshot> e = it.next();
                Snapshot s = e.getValue();
                if (!s.key.equals(key) || s.frozen) continue;
                if (when - s.at > LIVE_MAX_MS) it.remove();   // not seen for too long to say where it is
                else e.setValue(s.frozenAt(Math.max(when, s.at)));
            }
        }
    }

    /** What this player was doing on this server, or null if it was not seen lately. A live one is frozen now. */
    static Snapshot take(String address, String player) {
        String key = Auth.addressKey(address);
        synchronized (SEEN) {
            Snapshot s = SEEN.get(slot(key, player));
            if (s == null) return null;
            long t = now();
            if (s.frozen) return t - s.at > FROZEN_MAX_MS ? null : s;
            return t - s.at > LIVE_MAX_MS ? null : s.frozenAt(t);
        }
    }

    // ------------------------------------------------------------------ holding the new player

    /** Told when the phone's own output must be silent (true) or may be heard again. May be called from any thread. */
    interface MuteListener {
        void mute(boolean on);
    }

    /** However it ends, nobody is held longer than this: a stuck job must not leave the phone silent. */
    static final long HOLD_MAX_MS = 20000;

    private static final Object HOLD = new Object();
    private static String heldPlayer;        // null = nobody
    private static boolean heldPhone;        // the held player is this phone, so its output is what gets muted
    private static long heldUntil, holdSeq;
    private static MuteListener muteListener;

    /** Holds this player. Returns what to hand to {@link #release}. */
    static long hold(String player, boolean phone) {
        long id;
        MuteListener l;
        synchronized (HOLD) {
            heldPlayer = player;
            heldPhone = phone;
            heldUntil = now() + HOLD_MAX_MS;
            id = ++holdSeq;
            l = muteListener;
        }
        if (l != null && phone) l.mute(true);
        return id;
    }

    /** Ends that hold, unless a newer one has replaced it. */
    static void release(long id) {
        MuteListener l;
        boolean phone;
        synchronized (HOLD) {
            if (id != holdSeq || heldPlayer == null) return;
            phone = heldPhone;
            heldPlayer = null;
            heldPhone = false;
            l = muteListener;
            HOLD.notifyAll();
        }
        if (l != null && phone) l.mute(false);
    }

    private static boolean heldLocked(String player) {
        return heldPlayer != null && now() < heldUntil && heldPlayer.equalsIgnoreCase(player);
    }

    static boolean holds(String player) {
        synchronized (HOLD) {
            return heldLocked(player);
        }
    }

    /** Blocks (a worker thread, never the UI thread) until this player is not held, or the hold runs out. */
    static void awaitRelease(String player) {
        if (player == null) return;
        synchronized (HOLD) {
            while (heldLocked(player)) {
                try {
                    HOLD.wait(Math.max(1, heldUntil - now()));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        }
    }

    /** The service that plays the phone's audio; it is told at once if a hold is already on. */
    static void setMuteListener(MuteListener l) {
        boolean on;
        synchronized (HOLD) {
            muteListener = l;
            on = heldPlayer != null && heldPhone && now() < heldUntil;
        }
        if (l != null) l.mute(on);
    }

    // ------------------------------------------------------------------ leaving one server for another

    /** What the phone leaves behind when it moves to another server. */
    static final class Handoff {
        final String key;         // the server left
        final String player;      // the player that was controlled there, as that server knows it
        final boolean phone;      // that player is this phone (through either connection)
        final Snapshot seen;      // what it was doing; null if unknown

        Handoff(String key, String player, boolean phone, Snapshot seen) {
            this.key = key;
            this.player = player;
            this.phone = phone;
            this.seen = seen;
        }
    }

    /**
     * Call before the new server's settings replace the live ones: afterwards the player ID of this phone
     * is the one for the new connection, and which player we controlled is no longer to be had.
     * Returns null when nothing was being played from here.
     */
    static Handoff leaving(Context c) {
        Context app = c.getApplicationContext();
        if (Prefs.host(app).length() == 0) return null;   // first run: nothing to carry over
        String address = Prefs.hostPort(app);
        String player = Prefs.player(app);
        boolean phone = SlimProtoService.isOwnMac(app, player);
        if (phone && !Prefs.phonePlayer(app)) return null;   // this phone was only a remote
        return new Handoff(Auth.addressKey(address), player, phone, take(address, player));
    }

    private static Job current;

    /**
     * Call after the new server's settings are live. Carries the music over if the player left behind is
     * known to the new server; in the background, as the phone's own player may still be connecting.
     */
    static void arrive(Context c, Handoff from) {
        arrive(c, from, null, null);
    }

    /** As above; {@code given} is the plan the look at this server made, {@code where} its name if the app moved here by itself. */
    private static void arrive(Context c, Handoff from, Plan given, String where) {
        if (from == null) return;
        final Context app = c.getApplicationContext();
        String address = Prefs.hostPort(app);
        String key = Auth.addressKey(address);
        String to = Prefs.player(app);
        boolean toPhone = SlimProtoService.isOwnMac(app, to);
        if (key.equals(from.key)) return;                  // the same server again
        if (to.equalsIgnoreCase(from.player)) return;      // the same player: Lyrion sees it reconnect, nothing to sync
        if (toPhone && !Prefs.phonePlayer(app)) return;    // no phone player over there
        // Before anything connects: from here the new player is held until the job has decided and acted
        Job job = new Job(new LiveLms(address), new LiveEnv(app, key), from, to, hold(to, toPhone), given, where);
        synchronized (ResumeSync.class) {
            if (current != null) current.cancel();
            current = job;
        }
        Thread t = new Thread(job, "ResumeSync");
        t.setDaemon(true);
        t.start();
    }

    // ------------------------------------------------------------------ moving on by itself

    /** What {@link #handOff} found. */
    static final int HANDED_OFF = 0, NOT_POSSIBLE = 1, TRY_AGAIN = 2;

    /** Asked just before the phone moves: does the caller still want it to? (The user may have chosen a server meanwhile.) */
    interface Gate {
        boolean open();
    }

    /** The result of looking at a server as a place to carry the session to. */
    static final class Probe {
        int result = NOT_POSSIBLE;   // HANDED_OFF here means "yes, go there"
        String why = "";
        Plan plan;
        Entry old;
    }

    /**
     * The player this phone would control on this saved server, or null if there is none (the phone is not a
     * player there and no other player is chosen). The same answer {@link Prefs#player} gives once it is in use.
     */
    static String targetPlayer(Context app, Servers.Server s) {
        String id = s.player;
        if (id == null || SlimProtoService.LEGACY_SHARED_MAC.equalsIgnoreCase(id) || SlimProtoService.isOwnMac(app, id)) {
            if (!s.phone) return null;
            boolean bridge = "bridge".equals(s.link) || ("auto".equals(s.link) && Prefs.isUrl(s.host));
            String direct = SlimProtoService.directMac(app);
            return bridge ? BridgeLink.mac(direct) : direct;
        }
        return id;
    }

    /**
     * Looks at a server without touching anything: does it know the player we were using, does its session
     * look like the one we were playing, and what would have to be done to pick it up. Never throws.
     *
     * {@code strict} is for moving without being asked, where a mistake would put the phone on another Lyrion
     * server that merely remembers this phone's player from some time ago: then we must have seen the session
     * lately, and the server must show one of the same length (and, on the same track, the same duration).
     */
    static Probe probe(Lms lms, Env env, Handoff from, String to, boolean strict) {
        Probe r = new Probe();
        try {
            JSONObject res = lms.call("", Rpc.cmd("players", "0", "99"));
            if (res == null) {
                r.result = TRY_AGAIN;
                r.why = "it gave no list of players";
                return r;
            }
            JSONArray loop = res.optJSONArray("players_loop");
            if (loop == null) loop = new JSONArray();
            Entry old = find(loop, from.player);
            if (old == null) {
                r.why = from.player + " is not known there: another Lyrion server";
                return r;
            }
            JSONObject st = lms.call(from.player, Rpc.cmd("status", "-", "1"));
            Plan p = plan(old, st, loop, to, from.player, from.phone, from.seen, localPlayhead(from.player), env.now());
            if (p.skip != null) {
                r.why = p.skip;
                return r;
            }
            if (strict) {
                if (from.seen == null) {
                    r.why = "no recent figures for the old player to compare with";
                    return r;
                }
                if (!sameSession(from.seen, st)) {
                    r.why = "its session is not the one we were playing";
                    return r;
                }
            }
            r.plan = p;
            r.old = old;
            r.result = HANDED_OFF;
        } catch (Exception e) {
            r.result = TRY_AGAIN;
            r.why = String.valueOf(e);
        }
        return r;
    }

    /** Does this status reply describe the session we saw: as many tracks, and on the same track the same length? */
    static boolean sameSession(Snapshot seen, JSONObject st) {
        if (st == null || st.optInt("playlist_tracks", 0) != seen.tracks) return false;
        int index = st.has("playlist_cur_index") ? st.optInt("playlist_cur_index", -1) : -1;
        double duration = st.optDouble("duration", 0);
        if (index == seen.index && seen.duration > 0 && duration > 0) return Math.abs(duration - seen.duration) <= 1.5;
        return true;
    }

    /**
     * The server in use has been lost: tries to carry on from this one, without asking. If it is the same
     * Lyrion server under another address, the app switches to it and the music is picked up there (see the
     * class description), and this returns HANDED_OFF. Otherwise nothing is changed. Blocks for a few seconds;
     * not for the UI thread.
     */
    static int handOff(Context c, Servers.Server s, Gate gate) {
        Context app = c.getApplicationContext();
        Env env = new LiveEnv(app, s.key());
        Handoff from = leaving(app);
        if (from == null) {
            env.log("nothing was being played from here: nothing to carry over");
            return NOT_POSSIBLE;
        }
        if (s.key().equals(from.key)) return NOT_POSSIBLE;
        String to = targetPlayer(app, s);
        if (to == null) {
            env.log(s.name + ": the phone is not a player there");
            return NOT_POSSIBLE;
        }
        Probe pr = probe(new LiveLms(s.address()), env, from, to, true);
        if (pr.result != HANDED_OFF) {
            env.log(s.name + ": " + pr.why);
            return pr.result;
        }
        if (!gate.open()) return NOT_POSSIBLE;
        env.log("carrying on at " + s.name + " as " + pr.old.name + " is known there");

        // what a chosen server gets (see SetupActivity.test), then the carrying over itself
        Servers.activate(Prefs.get(app), s);
        ServerWatch.reset();
        SlimProtoService.start(app);
        arrive(app, from, pr.plan, s.name);
        if (to.equalsIgnoreCase(from.player)) env.say("Connected to " + s.name);   // the same player carries on by itself: no job to say so
        new Handler(Looper.getMainLooper()).post(new Runnable() {
            @Override
            public void run() {
                Activity a = Auth.foreground();   // the screens still show the old server: start again from home
                if (a != null) a.startActivity(new Intent(a, HomeActivity.class).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP));
            }
        });
        return HANDED_OFF;
    }

    // ------------------------------------------------------------------ the job

    /** The new server, as the job talks to it. */
    interface Lms {
        /** One JSON-RPC request; null if the answer had no result. */
        JSONObject call(String player, JSONArray cmd) throws Exception;
    }

    /** The world around the job. */
    interface Env {
        long now();

        void sleep(long ms) throws InterruptedException;

        void log(String text);

        /** Tells the user (a toast). */
        void say(String text);

        /** The phone moved on to yet another server: stop. */
        boolean cancelled();
    }

    private static final class LiveLms implements Lms {
        private final String address;

        LiveLms(String address) {
            this.address = address;
        }

        @Override
        public JSONObject call(String player, JSONArray cmd) throws Exception {
            return LyrionRpcClient.sendCommandUnheld(address, player, cmd);
        }
    }

    private static final class LiveEnv implements Env {
        private final Context app;
        private final String key;
        private final Handler main = new Handler(Looper.getMainLooper());

        LiveEnv(Context app, String key) {
            this.app = app;
            this.key = key;
        }

        @Override
        public long now() {
            return ResumeSync.now();
        }

        @Override
        public void sleep(long ms) throws InterruptedException {
            Thread.sleep(ms);
        }

        @Override
        public void log(String text) {
            SlimProtoService.log("resume: " + text);
        }

        @Override
        public void say(final String text) {
            main.post(new Runnable() {
                @Override
                public void run() {
                    Toast.makeText(app, text, Toast.LENGTH_LONG).show();
                }
            });
        }

        @Override
        public boolean cancelled() {
            return !Auth.addressKey(Prefs.hostPort(app)).equals(key);
        }
    }

    /** A player as the "players" list shows it. */
    static final class Entry {
        final String id, name;
        final boolean connected, power;

        Entry(String id, String name, boolean connected, boolean power) {
            this.id = id;
            this.name = name;
            this.connected = connected;
            this.power = power;
        }
    }

    static Entry find(JSONArray players, String id) {
        for (int i = 0; players != null && i < players.length(); i++) {
            JSONObject o = players.optJSONObject(i);
            if (o == null || !id.equalsIgnoreCase(o.optString("playerid"))) continue;
            return new Entry(o.optString("playerid"), o.optString("name", id), flag(o, "connected"), flag(o, "power"));
        }
        return null;
    }

    /** Lyrion writes yes/no as 1/0. */
    private static boolean flag(JSONObject o, String name) {
        Object v = o.opt(name);
        if (v instanceof Boolean) return (Boolean) v;
        if (v instanceof Number) return ((Number) v).intValue() != 0;
        return v != null && ("1".equals(v.toString()) || "true".equalsIgnoreCase(v.toString()));
    }

    /** What to do about the old player's session. */
    static final class Plan {
        String skip;           // why there is nothing to carry over; null when there is
        boolean play;          // it was playing: the new player must be on and get the music going
        boolean restart;       // nothing is streaming it any more: start the track again at the saved position
        boolean move;          // Lyrion still has the old player (the phone just left) playing: sync, unsync, as Squeezer does
        boolean live;          // something still streams the old session, so the new player joins it and stays
        boolean measured;      // the position comes from how far the phone's own player got, not from the clock
        int index, seconds, tracks;
    }

    /**
     * Decides from what the server says about the old player (its status, and the players list) and from
     * what we saw while we were still connected. The server knows which track the old player was on and its
     * playlist; only we know whether it was playing and how far in, as the server stops the player the moment
     * it disconnects. A position of ours for another track than the server's is out of date: the track
     * changed after we last looked, so the server's own figure is the better one.
     *
     * {@code localNow} is how far the phone's own player has played into its stream right now (-1 if it
     * is not playing or the old player is not this phone) and {@code now} the clock: together they tell where
     * the music has got to since the server was last heard from.
     */
    static Plan plan(Entry from, JSONObject status, JSONArray players, String toId, String fromId,
                     boolean fromIsPhone, Snapshot seen, long localNow, long now) {
        Plan p = new Plan();
        JSONObject st = status == null ? new JSONObject() : status;
        int tracks = st.has("playlist_tracks") ? st.optInt("playlist_tracks", 0) : seen != null ? seen.tracks : 0;
        int index = st.has("playlist_cur_index") ? st.optInt("playlist_cur_index", -1) : seen != null ? seen.index : -1;
        if (tracks <= 0 || index < 0 || index >= tracks) {
            p.skip = "the old player had nothing queued";
            return p;
        }
        boolean sameTrack = seen != null && seen.index == index;
        p.play = seen != null ? seen.playing : "play".equals(st.optString("mode"));
        double at;
        if (sameTrack) {
            double carried = seen.carriedTo(localNow, now);
            p.measured = carried >= 0;
            at = p.measured ? carried : seen.elapsed;
        } else {
            at = Math.max(0, st.optDouble("time", 0));
        }
        double length = sameTrack && seen.duration > 0 ? seen.duration : st.optDouble("duration", 0);
        if (length > 0 && at >= length) at = length - 1;
        p.index = index;
        p.tracks = tracks;
        p.seconds = (int) Math.max(0, p.measured ? Math.round(at) : at);
        // Something is still streaming the playlist if the old player is a live speaker we were only
        // controlling, or another player of its sync group is on: then syncing joins that stream.
        // The phone we just left is never "live", even if Lyrion has not noticed it going yet.
        p.live = (from.connected && !fromIsPhone) || othersActive(players, st, toId, fromId);
        // The phone we just left can still be on Lyrion's books as connected and playing, for the time it takes
        // to notice the connection is gone. Lyrion then knows where it is (it carries on counting), so the new
        // player is simply moved onto it: no position of ours needed, and nothing restarted twice.
        p.move = p.play && !p.live && from.connected && fromIsPhone;
        p.restart = p.play && !p.live && !p.move;
        return p;
    }

    private static boolean othersActive(JSONArray players, JSONObject st, String toId, String fromId) {
        String slaves = st.optString("sync_slaves", "");
        for (String id : slaves.split(",")) {
            id = id.trim();
            if (id.length() == 0 || id.equalsIgnoreCase(toId) || id.equalsIgnoreCase(fromId)) continue;
            Entry e = find(players, id);
            if (e != null && e.connected && e.power) return true;
        }
        return false;
    }

    /** "playlist index N 0 0 {timeOffset: S}": play track N from S seconds in (fade 0, not "noplay"). */
    static JSONArray restartCmd(int index, int seconds) throws JSONException {
        JSONArray c = Rpc.cmd("playlist", "index", String.valueOf(index), "0", "0");
        c.put(new JSONObject().put("timeOffset", seconds));   // the seekdata hash is a positional argument
        return c;
    }

    static final class Job implements Runnable {
        static final long TOTAL_MS = 60000;      // everything, including waiting for the phone's player to appear
        static final long POLL_MS = 400;
        static final long SETTLE_MS = 500;       // after the last command, so the end of the wrong stream is not heard
        static final long VERIFY_MS = 4000;

        private final Lms lms;
        private final Env env;
        private final Handoff from;
        private final String to;
        private final long holdId;
        private final Plan given;       // already worked out by the look at this server before it was chosen; may be null
        private final String where;     // the server's name when the phone moved here by itself; null when the user chose it
        private volatile boolean cancelled;

        Job(Lms lms, Env env, Handoff from, String to, long holdId) {
            this(lms, env, from, to, holdId, null, null);
        }

        Job(Lms lms, Env env, Handoff from, String to, long holdId, Plan given, String where) {
            this.lms = lms;
            this.env = env;
            this.from = from;
            this.to = to;
            this.holdId = holdId;
            this.given = given;
            this.where = where;
        }

        void cancel() {
            cancelled = true;
        }

        private boolean stop() {
            return cancelled || env.cancelled();
        }

        private void unhold() {
            release(holdId);
        }

        @Override
        public void run() {
            try {
                go();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } catch (Exception e) {
                env.log("failed: " + e);
            } finally {
                unhold();   // whichever way it ended, the new player is let go
                synchronized (ResumeSync.class) {
                    if (current == this) current = null;
                }
            }
        }

        /** The players list; retried while the server (or the network) is still coming up. Null if it never answers. */
        private JSONArray players(long end) throws InterruptedException {
            for (;;) {
                if (stop()) return null;
                try {
                    JSONObject r = lms.call("", Rpc.cmd("players", "0", "99"));
                    if (r != null) {
                        JSONArray loop = r.optJSONArray("players_loop");
                        return loop != null ? loop : new JSONArray();   // no loop at all: no players
                    }
                } catch (Exception e) {
                    env.log("players: " + e);
                }
                if (env.now() + POLL_MS > end) return null;
                env.sleep(POLL_MS);
            }
        }

        private void go() throws Exception {
            final long begin = env.now();
            final long end = begin + TOTAL_MS;

            JSONArray loop = players(end);
            if (loop == null) {
                env.log("the new server did not answer");
                return;
            }
            Entry old = find(loop, from.player);
            if (old == null) {
                // not known there: another Lyrion server altogether, whose own session goes on
                env.log(from.player + " is not on the new server, nothing to carry over");
                return;
            }
            env.log("the same server: " + old.name + " (" + from.player + ") is known there");

            // Decided now, before the phone's own player has even connected: what the old player was doing is
            // there to read already, and nothing waits on the phone for it. Whatever the answer, the new player
            // is let go as soon as it has been dealt with (here at once if the answer is to leave it be).
            Plan p = given;
            if (p == null) {
                JSONObject st = lms.call(from.player, Rpc.cmd("status", "-", "1"));
                p = plan(old, st, loop, to, from.player, from.phone, from.seen, localPlayhead(from.player), env.now());
            }
            if (p.skip != null) {
                env.log(p.skip);
                return;
            }
            env.log("old player at track " + (p.index + 1) + ", " + p.seconds + " s, "
                    + (p.play ? "was playing" : "was not playing") + (from.seen == null ? " (server's figures)" : "")
                    + (p.measured ? " (by the phone's own player)" : "")
                    + (p.restart ? ": restarting it" : p.move ? ": moving it" : ": joining"));

            // Lyrion can only play to a player that is connected, and the phone's own is only just starting.
            // (The phone we left need not be waited for: it is ours to abandon, whatever Lyrion still thinks.)
            Entry target = find(loop, to);
            while (target == null || !target.connected) {
                if (env.now() >= end || env.now() - begin >= HOLD_MAX_MS) {
                    env.log("the new player " + to + " did not connect in time");
                    return;
                }
                env.sleep(POLL_MS);
                loop = players(end);
                if (loop == null) return;
                target = find(loop, to);
            }
            if (stop()) return;

            if (p.move) {   // Lyrion may have noticed the old phone going since the plan was made
                JSONArray fresh = players(end);
                Entry again = fresh == null ? null : find(fresh, from.player);
                if (again != null && !again.connected) {
                    env.log("the old player has dropped off since: restarting it instead");
                    p.move = false;
                    p.restart = true;
                }
            }
            if (p.play && !target.power) lms.call(to, Rpc.cmd("power", "1"));   // a player that is off does not get the stream
            // the new player joins the old one's group, so the old player's playlist becomes its own
            lms.call(from.player, Rpc.cmd("sync", to));
            // Whoever the restart is sent to plays it: the new player once it is on its own, else the old
            // one as the group's master.
            String runner = from.player;
            if (!p.live) {
                // The old player is not coming back. If it stayed the master, the new player would be a slave
                // of nothing and Lyrion would not stream to it: so the old one leaves, and the new player
                // keeps the playlist.
                lms.call(from.player, Rpc.cmd("sync", "-"));
                JSONObject mine = lms.call(to, Rpc.cmd("status", "-", "1"));
                if (mine != null && mine.optInt("playlist_tracks", 0) == p.tracks) {
                    runner = to;
                } else {
                    env.log("the playlist did not come across; staying in the old player's group");
                    lms.call(from.player, Rpc.cmd("sync", to));
                }
            }
            if (p.restart) lms.call(runner, restartCmd(p.index, restartAt(p)));

            // Done: the new player is playing (or standing) where the old one was. Let it be heard and seen.
            env.sleep(SETTLE_MS);
            unhold();
            String how = p.play ? "Carried on from " + old.name : "Synced to " + old.name;
            env.say(where != null ? "Connected to " + where + ". " + how : how);

            if (p.restart || p.move) {   // not part of the hold: only makes sure it took
                env.sleep(VERIFY_MS);
                if (stop()) return;
                JSONObject now = lms.call(to, Rpc.cmd("status", "-", "1"));
                if (now != null && !"play".equals(now.optString("mode"))) {
                    env.log(p.move ? "not playing after the move, restarting it" : "not playing yet, starting it once more");
                    lms.call(runner, restartCmd(p.index, restartAt(p)));
                }
            }
        }

        /**
         * Where to restart the track. The phone's own player goes on playing what it has buffered until the
         * new stream replaces it, so where it is now is better than where it was when the plan was made.
         */
        private int restartAt(Plan p) {
            if (!p.measured || from.seen == null) return p.seconds;
            double c = from.seen.carriedTo(localPlayhead(from.player), env.now());
            return c < 0 ? p.seconds : Math.max(p.seconds, (int) Math.round(c));
        }
    }
}
