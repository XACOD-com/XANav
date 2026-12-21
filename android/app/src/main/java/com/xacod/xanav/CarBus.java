package com.xacod.xanav;

import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.os.Binder;
import android.os.Bundle;
import android.os.IBinder;
import android.os.Parcel;

import org.json.JSONObject;

/**
 * Listens to the head unit's own car service (Yunovo NXOS: cn.yunovo.nxos.carservice), the same way its canbus app does:
 * the service hands out its binder through an open content provider; topics like "CanbusModule.data" carry the raw
 * canbox messages (Raise frames: [0x2E?, cmd, len, data…]). Read-only: XANav only listens and asks for values.
 */
class CarBus {
    static final String PROVIDER = "content://cn.yunovo.nxos.carservice.provider";
    static final String SVC = "cn.yunovo.nxos.carservice.INxCarService";
    static final String CB = "cn.yunovo.nxos.carservice.INxCallback";
    static final String[] TOPICS = { "CanbusModule.data", "CanbusModule.selectId", "CanbusModule.canboxVersion", "CanbusModule.checkid",
            "AppsModule.hostBackcar", "McuModule.accStatus", "SettingsModule.frontRadarEnable", "CanbusModule.cameraMode" };

    /** what the unit's own player tells the car service about the song (its Bluetooth music has no Android media session) */
    static final String[] MUSIC = { "AudioPolicyModule.sendPlayInfo", "BtModule.btMusicState" };
    private final String[] topics;

    interface Listener { void onTopic(String id, Bundle b); }

    private final Context ctx;
    private IBinder remote;
    private Listener listener;
    private final Binder callback = new Binder() {
        @Override protected boolean onTransact(int code, Parcel data, Parcel reply, int flags) throws android.os.RemoteException {
            if (code == 1) {
                try {
                    data.enforceInterface(CB);
                    Bundle b = data.readInt() != 0 ? Bundle.CREATOR.createFromParcel(data) : null;
                    if (b != null && listener != null) listener.onTopic(b.getString("id", ""), b);
                    if (reply != null) reply.writeNoException();
                } catch (Throwable e) { MainActivity.logStatic("carbus callback: " + e); }
                return true;
            }
            if (code == INTERFACE_TRANSACTION) { if (reply != null) reply.writeString(CB); return true; }
            return super.onTransact(code, data, reply, flags);
        }
    };

    CarBus(Context c) { this(c, TOPICS); }
    CarBus(Context c, String[] topics) { ctx = c; this.topics = topics; }

    /** the car service's binder, from its provider (null if this unit has no such service) */
    synchronized IBinder remote() {
        if (remote != null && remote.isBinderAlive()) return remote;
        remote = null;
        try (Cursor c = ctx.getContentResolver().query(Uri.parse(PROVIDER), null, null, null, null)) {
            if (c != null && c.getExtras() != null) remote = c.getExtras().getBinder("INxCarService");
        } catch (Throwable e) { MainActivity.logStatic("carbus: " + e); }
        return remote;
    }

    boolean available() { return remote() != null; }

    /** start receiving these topics */
    boolean listen(Listener l) {
        listener = l;
        IBinder r = remote(); if (r == null) return false;
        Parcel d = Parcel.obtain(), rep = Parcel.obtain();
        try {
            d.writeInterfaceToken(SVC); d.writeStringArray(topics); d.writeStrongBinder(callback); d.writeInt(0);
            r.transact(3, d, rep, 0); rep.readException();
            MainActivity.logStatic("carbus: listening to the car service");
            return true;
        } catch (Throwable e) { MainActivity.logStatic("carbus listen: " + e); return false; }
        finally { d.recycle(); rep.recycle(); }
    }

    void stop() {
        IBinder r = remote; if (r == null) return;
        Parcel d = Parcel.obtain(), rep = Parcel.obtain();
        try { d.writeInterfaceToken(SVC); d.writeStringArray(topics); d.writeStrongBinder(callback); r.transact(4, d, rep, 0); rep.readException(); }
        catch (Throwable ignored) { } finally { d.recycle(); rep.recycle(); }
        listener = null;
    }

    /** ask the car service for a value, e.g. "CanbusModule.canboxVersion" */
    Bundle get(String id) {
        IBinder r = remote(); if (r == null) return null;
        Parcel d = Parcel.obtain(), rep = Parcel.obtain();
        try {
            d.writeInterfaceToken(SVC); d.writeString(id); d.writeInt(1); new Bundle().writeToParcel(d, 0);
            r.transact(2, d, rep, 0); rep.readException();
            return rep.readInt() != 0 ? Bundle.CREATOR.createFromParcel(rep) : null;
        } catch (Throwable e) { return null; }
        finally { d.recycle(); rep.recycle(); }
    }

    /** song title and artist from a message whose fields we only know by meaning: {title, artist}, title null when there is none */
    static String[] song(Bundle b) {
        String[] r = new String[2];
        try { b.setClassLoader(CarBus.class.getClassLoader()); for (String k : b.keySet()) if (!"id".equals(k)) field(k, b.get(k), r, 0); }
        catch (Throwable e) { MainActivity.logStatic("song info: " + e); }
        return r;
    }
    private static void field(String k, Object v, String[] r, int deep) throws Exception {
        if (v == null || deep > 3) return;
        if (v instanceof Bundle) { for (String q : ((Bundle) v).keySet()) field(q, ((Bundle) v).get(q), r, deep + 1); return; }
        if (v instanceof JSONObject) { for (java.util.Iterator<String> i = ((JSONObject) v).keys(); i.hasNext(); ) { String q = i.next(); field(q, ((JSONObject) v).opt(q), r, deep + 1); } return; }
        if (!(v instanceof CharSequence)) return;
        String t = v.toString().trim(); if (t.isEmpty() || "null".equals(t)) return;
        if (t.startsWith("{")) { field(k, new JSONObject(t), r, deep + 1); return; }
        String n = k.toLowerCase(java.util.Locale.ROOT);
        if (n.contains("artist") || n.contains("singer") || n.contains("author")) { if (r[1] == null) r[1] = t; }
        else if ((n.contains("title") || n.contains("song") || n.contains("track") || n.equals("name") || n.contains("musicname")) && !t.matches("[0-9.:/ ]+")) { if (r[0] == null) r[0] = t; }
    }

    static String hex(byte[] b) { StringBuilder s = new StringBuilder(); if (b != null) for (byte x : b) s.append(String.format("%02X ", x)); return s.toString().trim(); }

    static JSONObject toJson(Bundle b) {
        JSONObject o = new JSONObject();
        if (b == null) return o;
        for (String k : b.keySet()) {
            try { Object v = b.get(k); o.put(k, v instanceof byte[] ? hex((byte[]) v) : String.valueOf(v)); } catch (Exception ignored) { }
        }
        return o;
    }
}
