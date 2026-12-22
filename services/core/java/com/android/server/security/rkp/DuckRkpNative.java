/*
 * Copyright (C) 2026 NEXTAOSP
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.android.server.security.rkp;

import co.nstant.in.cbor.model.Map;

/**
 * Fallback stub for optional vendor native RKP HAL.
 * Returning false from {@link #available()} routes Duck RKP cleanly through the standard
 * AOSP {@code IRemotelyProvisionedComponent} AIDL V1 path without requiring vendor HAL binaries.
 */
final class DuckRkpNative {
    private DuckRkpNative() {}

    static boolean available() {
        return false;
    }

    static byte[] signV2(Map publicKey, byte[] challenge) throws Exception {
        throw new UnsupportedOperationException("Vendor native RKP HAL not present");
    }

    static byte[] signV1(Map publicKey, byte[] challenge, byte[] eek, String fingerprint)
            throws Exception {
        throw new UnsupportedOperationException("Vendor native RKP HAL not present");
    }
}
