package com.p2pchat.daemon.crypto;

import org.signal.libsignal.protocol.state.PreKeyRecord;
import org.signal.libsignal.protocol.state.SignalProtocolStore;

import java.util.List;

/**
 * F-9: extends {@link SignalProtocolStore} with the inventory and retention cleanup
 * operations needed by {@link PreKeyManager}: listing/counting remaining one-time EC
 * pre-keys and pruning expired Kyber last-resort pre-keys.
 */
public interface ManagedPreKeyStore extends SignalProtocolStore {

    /** Every currently unconsumed one-time EC pre-key record, ordered by pre-key id. */
    List<PreKeyRecord> loadPreKeys();

    /** Count of currently unconsumed one-time EC pre-keys in storage. */
    int countPreKeys();

    /** Physically deletes one-time pre-keys that were first used at or before {@code cutoffMillis}. */
    void purgeConsumedPreKeys(long cutoffMillis);

    /** Physically deletes an expired Kyber pre-key and its base-key replay rows beyond retention. */
    void removeKyberPreKey(int kyberPreKeyId);
}
