/*
 * Copyright (c) 2020 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 * Modified 2026-12-13 for FM Plus Ultra.
 */

package com.hierynomus.smbj.share;

import com.hierynomus.mssmb2.messages.SMB2ReadResponse;
import com.hierynomus.mssmb2.messages.SMB2WriteResponse;
import com.hierynomus.smbj.common.SMBRuntimeException;
import com.hierynomus.smbj.io.ByteChunkProvider;
import com.hierynomus.smbj.connection.ConnectionAccessor;

import java.util.concurrent.Future;

import androidx.annotation.NonNull;

public class FileAccessor {
    private FileAccessor() {}

    /**
     * @see File#readAsync(long, int)
     */
    @NonNull
    public static Future<SMB2ReadResponse> readAsync(@NonNull File file, long offset, int length)
            throws SMBRuntimeException {
        return file.readAsync(offset, length);
    }

    // File.writeAsync returns only a byte count, losing the server status on failed writes.
    @NonNull
    public static Future<SMB2WriteResponse> writeAsync(@NonNull File file, ByteChunkProvider chunks) {
        return file.getDiskShare().writeAsync(file.getFileId(), chunks);
    }

    public static int getAvailableCredits(@NonNull File file) {
        return ConnectionAccessor.getAvailableCredits(
                file.getDiskShare().getTreeConnect().getSession().getConnection());
    }
}
