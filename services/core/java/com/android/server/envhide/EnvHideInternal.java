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

package com.android.server.envhide;

/**
 * Local service interface for resolving per-app bionic env-hide bitmasks during Zygote fork.
 */
public interface EnvHideInternal {
    int MASK_CMDLINE       = 1 << 0;
    int MASK_SELINUX_VINTF = 1 << 1;
    int MASK_RRO_MAPS      = 1 << 2;
    int MASK_PATHS         = 1 << 3;
    int MASK_PROPS         = 1 << 4;
    int MASK_MOUNTS_STATFS = 1 << 5;
    int MASK_ALL           = MASK_CMDLINE | MASK_SELINUX_VINTF | MASK_RRO_MAPS
                             | MASK_PATHS | MASK_PROPS | MASK_MOUNTS_STATFS;

    int resolveHideMaskForStart(int uid, int userId, String packageName,
            boolean isolated, boolean sdkSandbox);
}
