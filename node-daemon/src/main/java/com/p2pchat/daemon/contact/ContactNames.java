package com.p2pchat.daemon.contact;

import com.p2pchat.model.PeerId;
import com.p2pchat.storage.StorageService;
import com.p2pchat.storage.model.Contact;

import java.text.Normalizer;
import java.util.Locale;

/**
 * Rules for names that other people choose for themselves. A display name proves nothing, so it
 * must not look like a verified {@code @username} or copy a contact the user already has.
 *
 * <p>Look-alike letters from other scripts are not detected; the "New contact" label and the
 * safety code cover those.
 */
public final class ContactNames {

    private ContactNames() {
    }

    /** The name without invisible characters, or {@code null} if empty or posing as a username. */
    public static String clean(String claimed) {
        if (claimed == null) {
            return null;
        }
        String visible = claimed.replaceAll("[\\p{Cc}\\p{Cf}]", "").strip();
        if (visible.isEmpty() || Normalizer.normalize(visible, Normalizer.Form.NFKC).strip().startsWith("@")) {
            return null;
        }
        return visible;
    }

    /** {@link #clean}, and also {@code null} if another contact already goes by this name. */
    public static String unclaimed(StorageService storage, PeerId peer, String claimed) {
        String name = clean(claimed);
        if (name == null) {
            return null;
        }
        String key = key(name);
        for (Contact other : storage.listContacts()) {
            if (!other.peerId().equals(peer)
                    && (key.equals(key(other.displayName())) || key.equals(key(other.handle())))) {
                return null;
            }
        }
        return name;
    }

    /** After the user adds {@code added}, unaccepted contacts using the same name lose it. */
    static void demoteLookalikes(StorageService storage, PeerId added) {
        Contact contact = storage.getContact(added);
        if (contact == null) {
            return;
        }
        String name = key(contact.displayName());
        String handle = key(contact.handle());
        for (Contact other : storage.listContacts()) {
            String otherName = key(other.displayName());
            if (!other.peerId().equals(added) && !storage.isContactAccepted(other.peerId())
                    && !otherName.isEmpty() && (otherName.equals(name) || otherName.equals(handle))) {
                storage.updateContactDisplayName(other.peerId(), other.peerId().value());
            }
        }
    }

    private static String key(String name) {
        if (name == null) {
            return "";
        }
        String normal = Normalizer.normalize(name, Normalizer.Form.NFKC)
                .replaceAll("[\\p{Cc}\\p{Cf}]", "")
                .replaceAll("\\s+", " ")
                .strip()
                .toLowerCase(Locale.ROOT);
        return normal.startsWith("@") ? normal.substring(1) : normal;
    }
}
