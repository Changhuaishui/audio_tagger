package com.example.tagger.shizuku;

import android.os.ParcelFileDescriptor;
import com.example.tagger.shizuku.RemoteFileEntry;
import com.example.tagger.shizuku.RemoteProbeResult;

interface IPrivateFileService {
    void destroy() = 16777114;

    RemoteProbeResult probe(boolean verifyWrite) = 1;

    RemoteFileEntry stat(String relativePath) = 2;

    List<RemoteFileEntry> listChildren(String relativePath, int offset, int limit) = 3;

    ParcelFileDescriptor openFile(String relativePath, int mode) = 4;

    String renameFile(String relativePath, String newName) = 5;
}
