package de.robv.android.xposed.callbacks;

import android.content.res.XResources;
import android.view.View;

public abstract class XC_LayoutInflated extends XCallback {
    public XC_LayoutInflated() { super(); }
    public XC_LayoutInflated(int priority) { super(priority); }

    public static final class LayoutInflatedParam extends XCallback.Param {
        public View view;
        public XResources res;
        public String variant;
    }

    public abstract void handleLayoutInflated(LayoutInflatedParam liparam) throws Throwable;

    public class Unhook implements IXUnhook<XC_LayoutInflated> {
        private final String resDir;
        private final int id;

        public Unhook(String resDir, int id) {
            this.resDir = resDir;
            this.id = id;
        }

        public int getId() { return id; }

        @Override
        public XC_LayoutInflated getCallback() { return XC_LayoutInflated.this; }

        @Override
        public void unhook() {}
    }
}
