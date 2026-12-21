package com.p2pchat.crypto;

import org.signal.libsignal.protocol.IdentityKey;
import org.signal.libsignal.protocol.InvalidKeyException;
import org.signal.libsignal.protocol.ecc.ECPublicKey;
import org.signal.libsignal.protocol.kem.KEMPublicKey;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

/**
 * Length-prefixed binary wire codec for {@link PreKeyBundlePool} (F-9).
 *
 * <p>Uses a fixed 3-byte magic prefix ({@code 'P','K','P'}) + version byte ({@code 1}). Legacy
 * single-bundle {@link PreKeyBundleCodec} payloads begin with a Signal {@code registrationId}
 * (1..16380, whose leading byte is always {@code 0x00}), making pool and legacy payloads cleanly
 * distinguishable without ambiguity.
 */
public final class PreKeyBundlePoolCodec {

    private static final byte MAGIC_0 = 'P';
    private static final byte MAGIC_1 = 'K';
    private static final byte MAGIC_2 = 'P';
    private static final byte VERSION = 1;

    static final int MAX_ONE_TIME_KEYS = 256;
    private static final int MAX_KEY_FIELD_BYTES = 8192;

    private PreKeyBundlePoolCodec() {
    }

    public static boolean looksLikePool(byte[] data) {
        return data != null
                && data.length >= 4
                && data[0] == MAGIC_0
                && data[1] == MAGIC_1
                && data[2] == MAGIC_2;
    }

    public static byte[] encode(PreKeyBundlePool pool) {
        if (pool.oneTimePreKeys().size() > MAX_ONE_TIME_KEYS) {
            throw new IllegalArgumentException("OPK pool exceeds max size: " + pool.oneTimePreKeys().size());
        }
        try {
            ByteArrayOutputStream buffer = new ByteArrayOutputStream();
            DataOutputStream out = new DataOutputStream(buffer);
            out.writeByte(MAGIC_0);
            out.writeByte(MAGIC_1);
            out.writeByte(MAGIC_2);
            out.writeByte(VERSION);

            out.writeInt(pool.registrationId());
            out.writeInt(pool.deviceId());
            writeBytes(out, pool.identityKey());
            out.writeInt(pool.signedPreKeyId());
            writeBytes(out, pool.signedPreKey());
            writeBytes(out, pool.signedPreKeySignature());
            out.writeInt(pool.kyberPreKeyId());
            writeBytes(out, pool.kyberPreKey());
            writeBytes(out, pool.kyberPreKeySignature());

            out.writeInt(pool.oneTimePreKeys().size());
            for (PreKeyBundlePool.OneTimePreKey opk : pool.oneTimePreKeys()) {
                out.writeInt(opk.preKeyId());
                writeBytes(out, opk.publicKey());
            }
            return buffer.toByteArray();
        } catch (IOException e) {
            throw new RuntimeException("Failed to encode PreKeyBundlePool", e);
        }
    }

    public static PreKeyBundlePool decode(byte[] data) throws InvalidKeyException {
        if (data == null || data.length < 4) {
            throw new IllegalArgumentException("Not a valid PreKeyBundlePool payload");
        }
        try {
            DataInputStream in = new DataInputStream(new ByteArrayInputStream(data));
            if (in.readByte() != MAGIC_0
                    || in.readByte() != MAGIC_1
                    || in.readByte() != MAGIC_2) {
                throw new IllegalArgumentException("Not a valid PreKeyBundlePool payload");
            }
            byte version = in.readByte();
            if (version != VERSION) {
                throw new IllegalArgumentException("Unsupported PreKeyBundlePool version: " + version);
            }

            int registrationId = in.readInt();
            int deviceId = in.readInt();
            byte[] identityKey = readBytes(in);
            new IdentityKey(identityKey);

            int signedPreKeyId = in.readInt();
            byte[] signedPreKey = readBytes(in);
            new ECPublicKey(signedPreKey);
            byte[] signedPreKeySignature = readBytes(in);

            int kyberPreKeyId = in.readInt();
            byte[] kyberPreKey = readBytes(in);
            new KEMPublicKey(kyberPreKey);
            byte[] kyberPreKeySignature = readBytes(in);

            int count = in.readInt();
            if (count < 0 || count > MAX_ONE_TIME_KEYS) {
                throw new IllegalArgumentException("Implausible OPK count in pool: " + count);
            }
            List<PreKeyBundlePool.OneTimePreKey> opks = new ArrayList<>(count);
            for (int i = 0; i < count; i++) {
                int preKeyId = in.readInt();
                byte[] publicKey = readBytes(in);
                new ECPublicKey(publicKey);
                opks.add(new PreKeyBundlePool.OneTimePreKey(preKeyId, publicKey));
            }
            if (in.available() != 0) {
                throw new IllegalArgumentException("Trailing bytes after PreKeyBundlePool: " + in.available());
            }

            return new PreKeyBundlePool(
                    registrationId, deviceId, identityKey,
                    signedPreKeyId, signedPreKey, signedPreKeySignature,
                    kyberPreKeyId, kyberPreKey, kyberPreKeySignature,
                    opks);
        } catch (IOException e) {
            throw new RuntimeException("Failed to decode PreKeyBundlePool", e);
        }
    }

    private static void writeBytes(DataOutputStream out, byte[] bytes) throws IOException {
        out.writeInt(bytes.length);
        out.write(bytes);
    }

    private static byte[] readBytes(DataInputStream in) throws IOException {
        int length = in.readInt();
        int available = in.available();
        if (length < 0 || length > MAX_KEY_FIELD_BYTES || length > available) {
            throw new IOException("Malformed length-prefixed field: length=" + length + ", available=" + available);
        }
        byte[] bytes = new byte[length];
        in.readFully(bytes);
        return bytes;
    }
}
