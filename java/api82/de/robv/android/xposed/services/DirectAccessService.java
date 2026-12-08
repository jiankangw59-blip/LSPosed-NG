package de.robv.android.xposed.services;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;

public final class DirectAccessService extends BaseService {
    @Override
    public boolean checkFileAccess(String filename, int mode) {
        File f = new File(filename);
        if (mode == F_OK) return f.exists();
        if ((mode & R_OK) != 0 && !f.canRead()) return false;
        if ((mode & W_OK) != 0 && !f.canWrite()) return false;
        if ((mode & X_OK) != 0 && !f.canExecute()) return false;
        return f.exists();
    }

    @Override
    public FileResult statFile(String filename) throws IOException {
        File f = new File(filename);
        return new FileResult(f.length(), f.lastModified());
    }

    @Override
    public byte[] readFile(String filename) throws IOException {
        try (InputStream is = new FileInputStream(filename)) {
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = is.read(buf)) > 0) baos.write(buf, 0, n);
            return baos.toByteArray();
        }
    }

    @Override
    public FileResult readFile(String filename, long previousSize, long previousTime) throws IOException {
        File f = new File(filename);
        long size = f.length();
        long time = f.lastModified();
        if (previousSize == size && previousTime == time) {
            return new FileResult(size, time);
        }
        return new FileResult(readFile(filename), size, time);
    }
}
