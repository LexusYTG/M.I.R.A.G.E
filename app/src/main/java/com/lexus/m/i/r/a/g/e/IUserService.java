package com.lexus.m.i.r.a.g.e;

import android.os.Binder;
import android.os.IBinder;
import android.os.IInterface;
import android.os.Parcel;
import android.os.RemoteException;
import android.view.MotionEvent;
import android.view.Surface;

public interface IUserService extends IInterface {
    String DESCRIPTOR = "com.lexus.m.i.r.a.g.e.IUserService";
    int T_EXIT = 1, T_SHELL = 2, T_INJECT = 3, T_KEY = 4, T_DESTROY = 16777114;
    int T_CREATE = 5, T_SURFACE = 6, T_RELEASE = 7;

    void destroy() throws RemoteException;
    void exit() throws RemoteException;
    String shell(String cmd) throws RemoteException;
    void inject(MotionEvent ev, int displayId) throws RemoteException;
    void key(int keyCode, int displayId) throws RemoteException;

    int createDisplay(int w, int h, int dpi, Surface s) throws RemoteException;
    void setSurface(Surface s) throws RemoteException;
    void releaseDisplay() throws RemoteException;

    abstract class Stub extends Binder implements IUserService {
        public Stub() { attachInterface(this, DESCRIPTOR); }

        @Override
        public IBinder asBinder() { return this; }

        public static IUserService asInterface(IBinder b) {
            if (b == null) return null;
            IInterface i = b.queryLocalInterface(DESCRIPTOR);
            if (i instanceof IUserService) return (IUserService) i;
            return new Proxy(b);
        }

        @Override
        protected boolean onTransact(int code, Parcel data, Parcel reply, int flags)
                throws RemoteException {
            if (code == T_DESTROY) {
                destroy();
                if (reply != null) reply.writeNoException();
                return true;
            }
            if (code < 1 || code > 7) return super.onTransact(code, data, reply, flags);
            data.enforceInterface(DESCRIPTOR);
            switch (code) {
                case T_EXIT:
                    exit();
                    if (reply != null) reply.writeNoException();
                    return true;
                case T_SHELL: {
                    String r = shell(data.readString());
                    reply.writeNoException();
                    reply.writeString(r);
                    return true;
                }
                case T_INJECT: {
                    MotionEvent ev = data.readInt() != 0
                            ? MotionEvent.CREATOR.createFromParcel(data) : null;
                    int d = data.readInt();
                    if (ev != null) inject(ev, d);
                    return true;
                }
                case T_CREATE: {
                    int w = data.readInt(), h = data.readInt(), dpi = data.readInt();
                    int id = createDisplay(w, h, dpi, Surface.CREATOR.createFromParcel(data));
                    reply.writeNoException();
                    reply.writeInt(id);
                    return true;
                }
                case T_SURFACE:
                    setSurface(data.readInt() != 0 ? Surface.CREATOR.createFromParcel(data) : null);
                    reply.writeNoException();
                    return true;
                case T_RELEASE:
                    releaseDisplay();
                    reply.writeNoException();
                    return true;
                case T_KEY: {
                    int k = data.readInt();
                    int d = data.readInt();
                    key(k, d);
                    return true;
                }
            }
            return false;
        }
    }

    class Proxy implements IUserService {
        private final IBinder remote;

        Proxy(IBinder remote) { this.remote = remote; }

        @Override
        public IBinder asBinder() { return remote; }

        private void simple(int code) throws RemoteException {
            Parcel d = Parcel.obtain();
            Parcel r = Parcel.obtain();
            try {
                d.writeInterfaceToken(DESCRIPTOR);
                remote.transact(code, d, r, 0);
                r.readException();
            } finally {
                d.recycle();
                r.recycle();
            }
        }

        private int call(int code, Surface s, int... args) throws RemoteException {
            Parcel d = Parcel.obtain();
            Parcel r = Parcel.obtain();
            try {
                d.writeInterfaceToken(DESCRIPTOR);
                for (int a : args) d.writeInt(a);
                s.writeToParcel(d, 0);
                remote.transact(code, d, r, 0);
                r.readException();
                return code == T_CREATE ? r.readInt() : 0;
            } finally {
                d.recycle();
                r.recycle();
            }
        }

        @Override
        public int createDisplay(int w, int h, int dpi, Surface s) throws RemoteException {
            return call(T_CREATE, s, w, h, dpi);
        }

        @Override
        public void setSurface(Surface s) throws RemoteException {
            Parcel d = Parcel.obtain();
            Parcel r = Parcel.obtain();
            try {
                d.writeInterfaceToken(DESCRIPTOR);
                d.writeInt(s != null ? 1 : 0);
                if (s != null) s.writeToParcel(d, 0);
                remote.transact(T_SURFACE, d, r, 0);
                r.readException();
            } finally {
                d.recycle();
                r.recycle();
            }
        }

        @Override
        public void releaseDisplay() throws RemoteException { simple(T_RELEASE); }

        @Override
        public void destroy() throws RemoteException { simple(T_DESTROY); }

        @Override
        public void exit() throws RemoteException { simple(T_EXIT); }

        @Override
        public String shell(String cmd) throws RemoteException {
            Parcel d = Parcel.obtain();
            Parcel r = Parcel.obtain();
            try {
                d.writeInterfaceToken(DESCRIPTOR);
                d.writeString(cmd);
                remote.transact(T_SHELL, d, r, 0);
                r.readException();
                return r.readString();
            } finally {
                d.recycle();
                r.recycle();
            }
        }

        @Override
        public void inject(MotionEvent ev, int displayId) throws RemoteException {
            Parcel d = Parcel.obtain();
            try {
                d.writeInterfaceToken(DESCRIPTOR);
                d.writeInt(1);
                ev.writeToParcel(d, 0);
                d.writeInt(displayId);
                remote.transact(T_INJECT, d, null, IBinder.FLAG_ONEWAY);
            } finally {
                d.recycle();
            }
        }

        @Override
        public void key(int keyCode, int displayId) throws RemoteException {
            Parcel d = Parcel.obtain();
            try {
                d.writeInterfaceToken(DESCRIPTOR);
                d.writeInt(keyCode);
                d.writeInt(displayId);
                remote.transact(T_KEY, d, null, IBinder.FLAG_ONEWAY);
            } finally {
                d.recycle();
            }
        }
    }
}
