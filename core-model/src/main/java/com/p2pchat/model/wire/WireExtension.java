package com.p2pchat.model.wire;

import java.util.Arrays;
import java.util.Objects;

/**
 * A single TLV-style trailing extension entry (DR-7) carried by bumped wire codecs.
 *
 * <p>Extension type values are unsigned 16-bit integers ({@code 0x0000..0xFFFF}). Types {@code >=
 * 0x8000} are <i>critical</i>: a receiver that does not recognize a critical extension MUST reject
 * the message, while unrecognized non-critical extensions ({@code < 0x8000}) are ignored so future
 * additive fields remain forward-compatible without bumping codec protocol versions.
 *
 * @param type unsigned 16-bit extension identifier ({@code 0..0xFFFF})
 * @param data extension payload bytes (non-null; defensive-copied)
 */
public record WireExtension(int type, byte[] data) {

    public static final int CRITICAL_TYPE_THRESHOLD = 0x8000;
    public static final int MAX_TYPE = 0xFFFF;
    public static final int MAX_DATA_LENGTH = 0xFFFF;

    public WireExtension {
        if (type < 0 || type > MAX_TYPE) {
            throw new IllegalArgumentException("Extension type out of range 0..0xFFFF: " + type);
        }
        Objects.requireNonNull(data, "Extension data must not be null");
        if (data.length > MAX_DATA_LENGTH) {
            throw new IllegalArgumentException("Extension data length exceeds 0xFFFF: " + data.length);
        }
        data = data.clone();
    }

    @Override
    public byte[] data() {
        return data.clone();
    }

    public boolean isCritical() {
        return type >= CRITICAL_TYPE_THRESHOLD;
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) {
            return true;
        }
        if (!(o instanceof WireExtension other)) {
            return false;
        }
        return type == other.type && Arrays.equals(data, other.data);
    }

    @Override
    public int hashCode() {
        return 31 * Integer.hashCode(type) + Arrays.hashCode(data);
    }
}
