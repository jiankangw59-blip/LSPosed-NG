package de.robv.android.xposed.services;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;

public abstract class BaseService {
    public static final int R_OK = 4;
    public static final int W_OK = 2;
    public static final int X_OK = 1;
    public static final int F_OK = 0;

    public boolean hasDirectFileAccess() { return true; }
    public abstract boolean checkFileAccess(String filename, int mode);
    public boolean checkFileExists(String filename) { return checkFileAccess(filename, F_OK); }
    public abstract FileResult statFile(String filename) throws IOException;
    public abstract byte[] readFile(String filename) throws IOException;
    public abstract FileResult readFile(String filename, long previousSize, long previousTime) throws IOException;
    public InputStream getFileInputStream(String filename) throws IOException {
        return new ByteArrayInputStream(readFile(filename));
    }
}
