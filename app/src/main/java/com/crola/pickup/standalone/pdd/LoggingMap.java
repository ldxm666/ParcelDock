package com.crola.pickup.standalone.pdd;

import android.util.Log;

import java.util.Collection;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;

/** Delegating Map that logs every JNI-side read, to see what SecureNative.sdr consumes. */
public class LoggingMap implements Map<String, Object> {
    private final HashMap<String, Object> inner = new HashMap<>();

    public LoggingMap(Map<?, ?> source) {
        for (Map.Entry<?, ?> e : source.entrySet()) {
            inner.put(String.valueOf(e.getKey()), e.getValue());
        }
    }

    private void log(String s) {
        Log.i("PddProbe", "  Map." + s);
    }

    @Override
    public Object get(Object key) {
        Object v = inner.get(key);
        log("get(" + key + ")=" + (v == null ? "null" : v.getClass().getSimpleName() + ":" + v));
        return v;
    }

    @Override
    public boolean containsKey(Object key) {
        boolean r = inner.containsKey(key);
        log("containsKey(" + key + ")=" + r);
        return r;
    }

    @Override
    public int size() {
        log("size=" + inner.size());
        return inner.size();
    }

    @Override
    public boolean isEmpty() {
        log("isEmpty=" + inner.isEmpty());
        return inner.isEmpty();
    }

    @Override
    public Set<Entry<String, Object>> entrySet() {
        log("entrySet");
        return inner.entrySet();
    }

    @Override
    public Set<String> keySet() {
        log("keySet");
        return inner.keySet();
    }

    @Override
    public Collection<Object> values() {
        log("values");
        return inner.values();
    }

    @Override
    public Object put(String key, Object value) {
        return inner.put(key, value);
    }

    @Override
    public Object remove(Object key) {
        return inner.remove(key);
    }

    @Override
    public void putAll(Map<? extends String, ?> m) {
        inner.putAll(m);
    }

    @Override
    public void clear() {
        inner.clear();
    }

    @Override
    public boolean containsValue(Object value) {
        return inner.containsValue(value);
    }
}
