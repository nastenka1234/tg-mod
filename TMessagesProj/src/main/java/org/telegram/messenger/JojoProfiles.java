package org.telegram.messenger;

import android.content.Context;
import android.content.SharedPreferences;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;
import org.telegram.messenger.browser.Browser;
import org.telegram.tgnet.TLRPC;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Iterator;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * JojoGram-only profile layer: name color, name icon, name status.
 * Data lives in the JojoGram worker, never on Telegram servers. It is re-applied every time a user
 * passes through MessagesController.putUser, so Telegram's own updates cannot erase it.
 */
public class JojoProfiles {

    private static final long POSITIVE_TTL = 3 * 60 * 1000L;
    private static final long NEGATIVE_TTL = 5 * 60 * 1000L;
    private static final int BATCH = 40;

    private static class Profile {
        int nameColor = -1;
        long iconEmojiId;
        long statusEmojiId;
        int profileColor = -1;
        long profileEmojiId;
        String gifts = "[]";
    }

    private static class Entry {
        Profile p; // null = this user has no JojoGram profile
        long at;
    }

    private static final ConcurrentHashMap<Long, Entry> cache = new ConcurrentHashMap<>();
    private static final Set<Long> pending = new HashSet<>();
    private static final ExecutorService io = Executors.newSingleThreadExecutor();
    private static volatile boolean loaded;
    private static volatile boolean flushScheduled;
    private static volatile long failUntil;
    private static boolean verifyHintShown;

    private static SharedPreferences prefs() {
        return ApplicationLoader.applicationContext.getSharedPreferences("jojo_profiles", Context.MODE_PRIVATE);
    }

    private static synchronized void load() {
        if (loaded) return;
        loaded = true;
        try {
            String raw = prefs().getString("cache", null);
            if (raw == null) return;
            JSONObject o = new JSONObject(raw);
            Iterator<String> it = o.keys();
            while (it.hasNext()) {
                String k = it.next();
                JSONObject j = o.getJSONObject(k);
                Entry e = new Entry();
                e.at = 0; // cached copy is shown immediately but refreshed soon
                Profile p = new Profile();
                p.nameColor = j.optInt("c", -1);
                p.iconEmojiId = j.optLong("i", 0);
                p.statusEmojiId = j.optLong("s", 0);
                p.profileColor = j.optInt("pc", -1);
                p.profileEmojiId = j.optLong("pi", 0);
                p.gifts = j.optString("g", "[]");
                e.p = p;
                cache.put(Long.parseLong(k), e);
            }
        } catch (Throwable ignore) {
        }
    }

    private static void persist() {
        io.execute(() -> {
            try {
                JSONObject o = new JSONObject();
                for (java.util.Map.Entry<Long, Entry> en : cache.entrySet()) {
                    Profile p = en.getValue().p;
                    if (p == null) continue;
                    JSONObject j = new JSONObject();
                    j.put("c", p.nameColor);
                    j.put("i", p.iconEmojiId);
                    j.put("s", p.statusEmojiId);
                    j.put("pc", p.profileColor);
                    j.put("pi", p.profileEmojiId);
                    j.put("g", p.gifts);
                    o.put(String.valueOf(en.getKey()), j);
                }
                prefs().edit().putString("cache", o.toString()).apply();
            } catch (Throwable ignore) {
            }
        });
    }

    /** Called for every user that enters MessagesController.putUser. Must stay cheap and never throw. */
    public static void onUser(int account, TLRPC.User user) {
        try {
            if (user == null || user.id <= 0 || !JojoConfig.enabled()) return;
            load();
            applyTo(user);
            if (user.id == UserConfig.getInstance(account).getClientUserId()) {
                boolean first;
                synchronized (syncedThisSession) {
                    first = syncedThisSession.add(user.id);
                }
                if (first && cache.get(user.id) != null && cache.get(user.id).p != null) {
                    scheduleSave(account, user.id, 5000, true);
                }
            }
            if (user.bot || user.deleted || user.id == 777000) return;
            Entry e = cache.get(user.id);
            long ttl = e != null && e.p == null ? NEGATIVE_TTL : POSITIVE_TTL;
            if (e == null || System.currentTimeMillis() - e.at > ttl) {
                want(user.id);
            }
        } catch (Throwable ignore) {
        }
    }

    /** Writes the cached JojoGram profile into the user object. Returns true if something changed. */
    private static boolean applyTo(TLRPC.User u) {
        Entry e = cache.get(u.id);
        if (e == null || e.p == null) return false;
        Profile p = e.p;
        boolean changed = false;
        if (p.nameColor >= 0) {
            if (!(u.color instanceof TLRPC.TL_peerColor)) {
                u.color = new TLRPC.TL_peerColor();
                changed = true;
            }
            if ((u.color.flags & 1) == 0 || u.color.color != p.nameColor) {
                u.color.flags |= 1;
                u.color.color = p.nameColor;
                changed = true;
            }
            if (p.iconEmojiId != 0 && ((u.color.flags & 2) == 0 || u.color.background_emoji_id != p.iconEmojiId)) {
                u.color.flags |= 2;
                u.color.background_emoji_id = p.iconEmojiId;
                changed = true;
            }
            u.flags2 |= 256;
        }
        if (p.profileColor >= 0) {
            if (!(u.profile_color instanceof TLRPC.TL_peerColor)) {
                u.profile_color = new TLRPC.TL_peerColor();
                changed = true;
            }
            if ((u.profile_color.flags & 1) == 0 || u.profile_color.color != p.profileColor) {
                u.profile_color.flags |= 1;
                u.profile_color.color = p.profileColor;
                changed = true;
            }
            if (p.profileEmojiId != 0 && ((u.profile_color.flags & 2) == 0 || u.profile_color.background_emoji_id != p.profileEmojiId)) {
                u.profile_color.flags |= 2;
                u.profile_color.background_emoji_id = p.profileEmojiId;
                changed = true;
            }
            u.flags2 |= 512;
        }
        if (p.statusEmojiId != 0) {
            long cur = 0;
            if (u.emoji_status instanceof TLRPC.TL_emojiStatus) {
                cur = ((TLRPC.TL_emojiStatus) u.emoji_status).document_id;
            }
            if (cur != p.statusEmojiId) {
                TLRPC.TL_emojiStatus s = new TLRPC.TL_emojiStatus();
                s.document_id = p.statusEmojiId;
                u.emoji_status = s;
                u.flags |= 1073741824;
                changed = true;
            }
        }
        return changed;
    }

    // ---------------- fetching other users ----------------

    private static void want(long id) {
        if (System.currentTimeMillis() < failUntil) return;
        synchronized (pending) {
            pending.add(id);
        }
        if (!flushScheduled) {
            flushScheduled = true;
            AndroidUtilities.runOnUIThread(JojoProfiles::flush, 400);
        }
    }

    private static void flush() {
        flushScheduled = false;
        final ArrayList<Long> ids = new ArrayList<>();
        synchronized (pending) {
            Iterator<Long> it = pending.iterator();
            while (it.hasNext() && ids.size() < BATCH) {
                ids.add(it.next());
                it.remove();
            }
            if (!pending.isEmpty() && !flushScheduled) {
                flushScheduled = true;
                AndroidUtilities.runOnUIThread(JojoProfiles::flush, 400);
            }
        }
        if (ids.isEmpty()) return;
        io.execute(() -> fetchBatch(ids));
    }

    private static void fetchBatch(ArrayList<Long> ids) {
        try {
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < ids.size(); i++) {
                if (i > 0) sb.append(',');
                sb.append(ids.get(i));
            }
            int[] fc = new int[1];
            String[] fr = new String[1];
            httpFull("GET", "/batch?ids=" + sb, null, null, fc, fr);
            if (fc[0] != 200 || fr[0] == null) {
                failUntil = System.currentTimeMillis() + 60 * 1000L;
                toast("JojoGram: can't reach profile server (" + (fc[0] == -1 ? fr[0] : "HTTP " + fc[0]) + ")", 5 * 60 * 1000L);
                return;
            }
            String body = fr[0];
            JSONObject all = new JSONObject(body);
            final ArrayList<Long> changedIds = new ArrayList<>();
            long now = System.currentTimeMillis();
            for (Long id : ids) {
                if (isDirty(id)) continue; // my own change is not on the server yet: never overwrite it
                JSONObject j = all.optJSONObject(String.valueOf(id));
                Entry e = new Entry();
                e.at = now;
                if (j != null) {
                    Profile p = new Profile();
                    p.nameColor = j.isNull("nameColor") ? -1 : j.optInt("nameColor", -1);
                    p.iconEmojiId = parseId(j.opt("iconEmojiId"));
                    p.statusEmojiId = parseId(j.opt("statusEmojiId"));
                    p.profileColor = j.isNull("profileColor") ? -1 : j.optInt("profileColor", -1);
                    p.profileEmojiId = parseId(j.opt("profileEmojiId"));
                    JSONArray g = j.optJSONArray("gifts");
                    p.gifts = g != null ? g.toString() : "[]";
                    e.p = p;
                }
                cache.put(id, e);
                changedIds.add(id);
            }
            persist();
            AndroidUtilities.runOnUIThread(() -> applyToLoaded(changedIds));
        } catch (Throwable t) {
            failUntil = System.currentTimeMillis() + 60 * 1000L;
        }
    }

    private static long parseId(Object o) {
        if (o == null || JSONObject.NULL.equals(o)) return 0;
        try {
            return Long.parseLong(String.valueOf(o));
        } catch (Throwable t) {
            return 0;
        }
    }

    /** UI thread: users already on screen get their JojoGram profile and the views refresh. */
    private static void applyToLoaded(ArrayList<Long> ids) {
        for (int a = 0; a < UserConfig.MAX_ACCOUNT_COUNT; a++) {
            if (!UserConfig.getInstance(a).isClientActivated()) continue;
            boolean any = false;
            for (Long id : ids) {
                TLRPC.User u = MessagesController.getInstance(a).getUser(id);
                if (u != null && applyTo(u)) {
                    any = true;
                    NotificationCenter.getInstance(a).postNotificationName(NotificationCenter.userEmojiStatusUpdated, u);
                }
            }
            if (any) {
                NotificationCenter.getInstance(a).postNotificationName(NotificationCenter.updateInterfaces,
                        MessagesController.UPDATE_MASK_NAME | MessagesController.UPDATE_MASK_EMOJI_STATUS);
            }
        }
    }

    // ---------------- saving my own profile ----------------

    private static long myId(int account) {
        return UserConfig.getInstance(account).getClientUserId();
    }

    private static String token(long id) {
        SharedPreferences p = prefs();
        String k = "tok_" + id;
        String t = p.getString(k, null);
        if (t == null) {
            String chars = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789";
            SecureRandom r = new SecureRandom();
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < 32; i++) sb.append(chars.charAt(r.nextInt(chars.length())));
            t = sb.toString();
            p.edit().putString(k, t).apply();
        }
        return t;
    }

    private static Profile mine(long id) {
        Entry e = cache.get(id);
        Profile p = new Profile();
        if (e != null && e.p != null) {
            p.nameColor = e.p.nameColor;
            p.iconEmojiId = e.p.iconEmojiId;
            p.statusEmojiId = e.p.statusEmojiId;
            p.profileColor = e.p.profileColor;
            p.profileEmojiId = e.p.profileEmojiId;
            p.gifts = e.p.gifts;
        }
        return p;
    }

    /** Called after the user saved name color / icon in Telegram's own color screen. */
    public static void mirrorMine(int account, TLRPC.User me) {
        try {
            if (me == null || !JojoConfig.enabled()) return;
            load();
            Profile p = mine(me.id);
            if (me.color instanceof TLRPC.TL_peerColor) {
                p.nameColor = (me.color.flags & 1) != 0 ? me.color.color : -1;
                p.iconEmojiId = (me.color.flags & 2) != 0 ? me.color.background_emoji_id : 0;
            }
            if (me.profile_color instanceof TLRPC.TL_peerColor) {
                p.profileColor = (me.profile_color.flags & 1) != 0 ? me.profile_color.color : -1;
                p.profileEmojiId = (me.profile_color.flags & 2) != 0 ? me.profile_color.background_emoji_id : 0;
            }
            store(account, me.id, p);
        } catch (Throwable ignore) {
        }
    }

    /** Called when the user picks / clears an emoji status for himself. */
    public static void mirrorStatus(int account, TLRPC.EmojiStatus status) {
        try {
            if (!JojoConfig.enabled()) return;
            load();
            long id = myId(account);
            if (id <= 0) return;
            Profile p = mine(id);
            if (status instanceof TLRPC.TL_emojiStatus) {
                p.statusEmojiId = ((TLRPC.TL_emojiStatus) status).document_id;
            } else if (status instanceof TLRPC.TL_emojiStatusEmpty) {
                p.statusEmojiId = 0;
            } else {
                return; // collectibles etc. are real Telegram things, not ours
            }
            store(account, id, p);
        } catch (Throwable ignore) {
        }
    }

    private static void store(int account, long id, Profile p) {
        Entry e = new Entry();
        e.p = p;
        e.at = System.currentTimeMillis();
        cache.put(id, e);
        setDirty(id, true);
        persist();
        scheduleSave(account, id, 1500, false);
    }

    private static boolean isDirty(long id) {
        try {
            return prefs().getBoolean("dirty_" + id, false);
        } catch (Throwable t) {
            return false;
        }
    }

    private static void setDirty(long id, boolean v) {
        try {
            prefs().edit().putBoolean("dirty_" + id, v).apply();
        } catch (Throwable ignore) {
        }
    }

    private static final Set<Long> saving = new HashSet<>();
    private static final Set<Long> syncedThisSession = new HashSet<>();
    private static long lastToastAt;
    private static long lastVerifyAt;
    private static int verifyTries;

    private static void toast(final String msg, long minGapMs) {
        long now = System.currentTimeMillis();
        if (now - lastToastAt < minGapMs) return;
        lastToastAt = now;
        AndroidUtilities.runOnUIThread(() -> {
            try {
                Toast.makeText(ApplicationLoader.applicationContext, msg, Toast.LENGTH_LONG).show();
            } catch (Throwable ignore) {
            }
        });
    }

    private static void scheduleSave(int account, long id, long delay) {
        scheduleSave(account, id, delay, false);
    }

    private static void scheduleSave(int account, long id, long delay, boolean quiet) {
        synchronized (saving) {
            if (!saving.add(id)) return; // a save is already queued, it will send the latest data
        }
        AndroidUtilities.runOnUIThread(() -> io.execute(() -> {
            synchronized (saving) {
                saving.remove(id);
            }
            save(account, id, quiet);
        }), delay);
    }

    private static void save(int account, long id, boolean quiet) {
        try {
            Entry e = cache.get(id);
            if (e == null || e.p == null) return;
            Profile p = e.p;
            JSONObject o = new JSONObject();
            o.put("nameColor", p.nameColor >= 0 ? p.nameColor : JSONObject.NULL);
            o.put("iconEmojiId", p.iconEmojiId != 0 ? String.valueOf(p.iconEmojiId) : JSONObject.NULL);
            o.put("statusEmojiId", p.statusEmojiId != 0 ? String.valueOf(p.statusEmojiId) : JSONObject.NULL);
            o.put("profileColor", p.profileColor >= 0 ? p.profileColor : JSONObject.NULL);
            o.put("profileEmojiId", p.profileEmojiId != 0 ? String.valueOf(p.profileEmojiId) : JSONObject.NULL);
            o.put("gifts", new JSONArray(p.gifts));
            final int[] code = new int[1];
            final String[] reply = new String[1];
            httpFull("POST", "/p/" + id, o.toString(), token(id), code, reply);
            String err = reply[0] == null ? "" : reply[0];
            if (code[0] == 200) {
                verifyTries = 0;
                setDirty(id, false);
                if (!quiet) toast("JojoGram: profile saved \u2713", 0);
                return;
            }
            if (code[0] == 403 && err.contains("not_verified")) {
                if (verifyTries < 4) {
                    verifyTries++;
                    AndroidUtilities.runOnUIThread(() -> autoVerify(account, id));
                    scheduleSave(account, id, 9000, quiet); // try again after the bot got our /start
                } else {
                    toast("JojoGram: verification failed. Open @" + JojoConfig.BOT_USERNAME + " and press START", 20000);
                }
            } else if (code[0] == 403 && (err.contains("banned") || err.contains("suspended"))) {
                toast("JojoGram: your account is restricted", 20000);
            } else if (code[0] == 429 || code[0] == -1 || code[0] >= 500) {
                toast("JojoGram: can't reach profile server (" + (code[0] == -1 ? err : "HTTP " + code[0]) + "), will retry", 30000);
                scheduleSave(account, id, 65 * 1000L, quiet);
            } else {
                toast("JojoGram: save failed (HTTP " + code[0] + " " + err + ")", 20000);
            }
        } catch (Throwable t) {
            toast("JojoGram: save error " + t.getClass().getSimpleName(), 20000);
        }
    }

    /** Sends "/start TOKEN" to the verification bot from the logged-in account, so the user never has to do it by hand. */
    private static void autoVerify(int account, long id) {
        long now = System.currentTimeMillis();
        if (now - lastVerifyAt < 5000) return;
        lastVerifyAt = now;
        final String bot = JojoConfig.BOT_USERNAME;
        if (bot == null || bot.isEmpty()) {
            toast("JojoGram: verification bot is not configured", 60000);
            return;
        }
        final String tok = token(id);
        try {
            MessagesController.getInstance(account).getUserNameResolver().resolve(bot, resolved -> {
                if (resolved == null || resolved == 0) {
                    AndroidUtilities.runOnUIThread(() -> openBotLink(id));
                    return;
                }
                final long peer = resolved;
                AndroidUtilities.runOnUIThread(() -> {
                    try {
                        SendMessagesHelper.getInstance(account).sendMessage(SendMessagesHelper.SendMessageParams.of("/start " + tok, peer));
                    } catch (Throwable t) {
                        openBotLink(id);
                    }
                });
            });
        } catch (Throwable t) {
            openBotLink(id);
        }
    }

    private static boolean verifyLinkOpened;

    private static void openBotLink(long id) {
        if (verifyLinkOpened) return;
        verifyLinkOpened = true;
        try {
            Browser.openUrl(ApplicationLoader.applicationContext, "https://t.me/" + JojoConfig.BOT_USERNAME + "?start=" + token(id));
        } catch (Throwable ignore) {
        }
    }

    // ---------------- tiny HTTP client ----------------

    private static String http(String method, String path, String body, String token) {
        int[] code = new int[1];
        String[] reply = new String[1];
        httpFull(method, path, body, token, code, reply);
        return code[0] == 200 ? reply[0] : null;
    }

    private static String httpFull(String method, String path, String body, String token, int[] code, String[] reply) {
        HttpURLConnection c = null;
        code[0] = -1;
        try {
            c = (HttpURLConnection) new URL(JojoConfig.WORKER_URL + path).openConnection();
            c.setRequestMethod(method);
            c.setConnectTimeout(8000);
            c.setReadTimeout(8000);
            c.setRequestProperty("accept", "application/json");
            if (token != null) c.setRequestProperty("x-token", token);
            if (body != null) {
                c.setDoOutput(true);
                c.setRequestProperty("content-type", "application/json");
                OutputStream os = c.getOutputStream();
                os.write(body.getBytes("UTF-8"));
                os.close();
            }
            code[0] = c.getResponseCode();
            InputStream is = code[0] >= 400 ? c.getErrorStream() : c.getInputStream();
            StringBuilder sb = new StringBuilder();
            if (is != null) {
                BufferedReader r = new BufferedReader(new InputStreamReader(is, "UTF-8"));
                String line;
                while ((line = r.readLine()) != null) sb.append(line);
                r.close();
            }
            reply[0] = sb.toString();
            return reply[0];
        } catch (Throwable t) {
            reply[0] = t.getClass().getSimpleName() + (t.getMessage() != null ? ": " + t.getMessage() : "");
            return null;
        } finally {
            if (c != null) c.disconnect();
        }
    }
}
