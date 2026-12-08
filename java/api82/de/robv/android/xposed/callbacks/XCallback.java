package de.robv.android.xposed.callbacks;

import android.os.Bundle;
import java.util.HashMap;

public abstract class XCallback implements Comparable<XCallback> {
    public static final int PRIORITY_DEFAULT = 50;
    public static final int PRIORITY_LOWEST = -10000;
    public static final int PRIORITY_HIGHEST = 10000;

    public final int priority;

    public XCallback() {
        this.priority = PRIORITY_DEFAULT;
    }

    public XCallback(int priority) {
        this.priority = priority;
    }

    @Override
    public int compareTo(XCallback other) {
        if (this == other) return 0;
        if (other.priority != this.priority) {
            return other.priority < this.priority ? -1 : 1;
        }
        return System.identityHashCode(this) < System.identityHashCode(other) ? -1 : 1;
    }

    public static abstract class Param {
        public final Object[] callbacks;
        private Bundle extra;
        private HashMap<String, Object> extraMap;

        protected Param() {
            this.callbacks = null;
        }

        public synchronized Bundle getExtra() {
            if (extra == null) extra = new Bundle();
            return extra;
        }

        public Object getObjectExtra(String key) {
            return extraMap != null ? extraMap.get(key) : null;
        }

        public void setObjectExtra(String key, Object o) {
            if (extraMap == null) extraMap = new HashMap<>();
            extraMap.put(key, o);
        }
    }
}
