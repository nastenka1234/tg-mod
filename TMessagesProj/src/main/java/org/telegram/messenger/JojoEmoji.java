package org.telegram.messenger;

import org.telegram.tgnet.TLObject;
import org.telegram.tgnet.TLRPC;

import java.util.ArrayList;

/**
 * Premium (custom) emoji between JojoGram users.
 *
 * Telegram's servers drop custom-emoji entities sent by non-Premium accounts. A plain text link entity
 * is never dropped, so on the way out every custom emoji is turned into a link entity on the SAME emoji
 * character (tg://emoji?id=DOCUMENT_ID) and on the way in (and when reloading) the link is turned back
 * into a real custom emoji entity. The message text is never changed, so a lone emoji is still shown big,
 * and people on normal Telegram simply see the normal fallback emoji.
 */
public class JojoEmoji {

    public static final String PREFIX = "tg://emoji?id=";

    /** Incoming / stored messages: link entity -> custom emoji entity. Safe to call many times. */
    public static void restore(TLRPC.Message m) {
        try {
            if (m == null || m.entities == null || m.entities.isEmpty()) return;
            for (int i = 0; i < m.entities.size(); i++) {
                TLRPC.MessageEntity e = m.entities.get(i);
                if (e instanceof TLRPC.TL_messageEntityTextUrl && e.url != null && e.url.startsWith(PREFIX)) {
                    long id;
                    try {
                        id = Long.parseLong(e.url.substring(PREFIX.length()));
                    } catch (Throwable t) {
                        continue;
                    }
                    TLRPC.TL_messageEntityCustomEmoji c = new TLRPC.TL_messageEntityCustomEmoji();
                    c.offset = e.offset;
                    c.length = e.length;
                    c.document_id = id;
                    m.entities.set(i, c);
                }
            }
        } catch (Throwable ignore) {
        }
    }

    /** Returns a NEW list (the local message keeps its own list untouched) or the same list if nothing to change. */
    private static ArrayList<TLRPC.MessageEntity> scrub(ArrayList<TLRPC.MessageEntity> list) {
        if (list == null || list.isEmpty()) return list;
        boolean has = false;
        for (int i = 0; i < list.size(); i++) {
            if (list.get(i) instanceof TLRPC.TL_messageEntityCustomEmoji) {
                has = true;
                break;
            }
        }
        if (!has) return list;
        ArrayList<TLRPC.MessageEntity> out = new ArrayList<>(list.size());
        for (int i = 0; i < list.size(); i++) {
            TLRPC.MessageEntity e = list.get(i);
            if (e instanceof TLRPC.TL_messageEntityCustomEmoji) {
                TLRPC.TL_messageEntityTextUrl u = new TLRPC.TL_messageEntityTextUrl();
                u.offset = e.offset;
                u.length = e.length;
                u.url = PREFIX + ((TLRPC.TL_messageEntityCustomEmoji) e).document_id;
                out.add(u);
            } else {
                out.add(e);
            }
        }
        return out;
    }

    /** Outgoing: called for every request right before it is serialized. Must never throw. */
    public static void scrubRequest(TLObject req) {
        try {
            if (req instanceof TLRPC.TL_messages_sendMessage) {
                TLRPC.TL_messages_sendMessage r = (TLRPC.TL_messages_sendMessage) req;
                r.entities = scrub(r.entities);
            } else if (req instanceof TLRPC.TL_messages_sendMedia) {
                TLRPC.TL_messages_sendMedia r = (TLRPC.TL_messages_sendMedia) req;
                r.entities = scrub(r.entities);
            } else if (req instanceof TLRPC.TL_messages_editMessage) {
                TLRPC.TL_messages_editMessage r = (TLRPC.TL_messages_editMessage) req;
                r.entities = scrub(r.entities);
            } else if (req instanceof TLRPC.TL_messages_sendMultiMedia) {
                TLRPC.TL_messages_sendMultiMedia r = (TLRPC.TL_messages_sendMultiMedia) req;
                if (r.multi_media != null) {
                    for (int i = 0; i < r.multi_media.size(); i++) {
                        TLRPC.TL_inputSingleMedia s = r.multi_media.get(i);
                        if (s != null) s.entities = scrub(s.entities);
                    }
                }
            }
        } catch (Throwable ignore) {
        }
    }
}
