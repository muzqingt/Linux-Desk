package com.termux.x11;

import android.os.Binder;
import android.os.IBinder;
import android.os.IInterface;
import android.os.Parcel;
import android.os.ParcelFileDescriptor;
import android.os.Parcelable;
import android.os.RemoteException;
import android.view.Surface;

/**
 * Hand-written replacement for termux-x11's `ICmdEntryInterface.aidl`.
 *
 * The AIDL compiler is unavailable on this host (the SDK's `aidl` is an
 * x86_64 binary and Termux's package is broken), and both ends of this
 * interface live in this APK anyway, so the wire format only has to be
 * self-consistent. Method order matches the original IDL.
 */
public interface ICmdEntryInterface extends IInterface {
    ParcelFileDescriptor getXConnection() throws RemoteException;

    ParcelFileDescriptor getLogcatOutput() throws RemoteException;

    void reportFatalError(String message) throws RemoteException;

    void windowChanged(Surface surface) throws RemoteException;

    void cursorWindowChanged(Surface surface) throws RemoteException;

    abstract class Stub extends Binder implements ICmdEntryInterface {
        private static final String DESCRIPTOR = "com.termux.x11.ICmdEntryInterface";
        private static final int TX_GET_X_CONNECTION = 1;
        private static final int TX_GET_LOGCAT_OUTPUT = 2;
        private static final int TX_REPORT_FATAL_ERROR = 3;
        private static final int TX_WINDOW_CHANGED = 4;
        private static final int TX_CURSOR_WINDOW_CHANGED = 5;

        public Stub() {
            attachInterface(this, DESCRIPTOR);
        }

        @Override
        public IBinder asBinder() {
            return this;
        }

        @Override
        public boolean onTransact(int code, Parcel data, Parcel reply, int flags)
                throws RemoteException {
            switch (code) {
                case TX_GET_X_CONNECTION: {
                    data.enforceInterface(DESCRIPTOR);
                    ParcelFileDescriptor result = getXConnection();
                    reply.writeNoException();
                    writePfd(reply, result);
                    return true;
                }
                case TX_GET_LOGCAT_OUTPUT: {
                    data.enforceInterface(DESCRIPTOR);
                    ParcelFileDescriptor result = getLogcatOutput();
                    reply.writeNoException();
                    writePfd(reply, result);
                    return true;
                }
                case TX_REPORT_FATAL_ERROR: {
                    data.enforceInterface(DESCRIPTOR);
                    reportFatalError(data.readString());
                    reply.writeNoException();
                    return true;
                }
                case TX_WINDOW_CHANGED: {
                    data.enforceInterface(DESCRIPTOR);
                    windowChanged(readSurface(data));
                    reply.writeNoException();
                    return true;
                }
                case TX_CURSOR_WINDOW_CHANGED: {
                    data.enforceInterface(DESCRIPTOR);
                    cursorWindowChanged(readSurface(data));
                    reply.writeNoException();
                    return true;
                }
                default:
                    return super.onTransact(code, data, reply, flags);
            }
        }

        public static ICmdEntryInterface asInterface(IBinder obj) {
            if (obj == null) return null;
            IInterface local = obj.queryLocalInterface(DESCRIPTOR);
            if (local instanceof ICmdEntryInterface) return (ICmdEntryInterface) local;
            return new Proxy(obj);
        }

        private static void writePfd(Parcel out, ParcelFileDescriptor pfd) {
            if (pfd == null) {
                out.writeInt(0);
            } else {
                out.writeInt(1);
                pfd.writeToParcel(out, Parcelable.PARCELABLE_WRITE_RETURN_VALUE);
            }
        }

        private static Surface readSurface(Parcel in) {
            return in.readInt() != 0 ? Surface.CREATOR.createFromParcel(in) : null;
        }

        private static class Proxy implements ICmdEntryInterface {
            private final IBinder remote;

            Proxy(IBinder remote) {
                this.remote = remote;
            }

            @Override
            public IBinder asBinder() {
                return remote;
            }

            private ParcelFileDescriptor readPfd(Parcel in) {
                return in.readInt() != 0
                        ? ParcelFileDescriptor.CREATOR.createFromParcel(in)
                        : null;
            }

            @Override
            public ParcelFileDescriptor getXConnection() throws RemoteException {
                Parcel data = Parcel.obtain();
                Parcel reply = Parcel.obtain();
                try {
                    data.writeInterfaceToken(DESCRIPTOR);
                    remote.transact(TX_GET_X_CONNECTION, data, reply, 0);
                    reply.readException();
                    return readPfd(reply);
                } finally {
                    reply.recycle();
                    data.recycle();
                }
            }

            @Override
            public ParcelFileDescriptor getLogcatOutput() throws RemoteException {
                Parcel data = Parcel.obtain();
                Parcel reply = Parcel.obtain();
                try {
                    data.writeInterfaceToken(DESCRIPTOR);
                    remote.transact(TX_GET_LOGCAT_OUTPUT, data, reply, 0);
                    reply.readException();
                    return readPfd(reply);
                } finally {
                    reply.recycle();
                    data.recycle();
                }
            }

            @Override
            public void reportFatalError(String message) throws RemoteException {
                Parcel data = Parcel.obtain();
                Parcel reply = Parcel.obtain();
                try {
                    data.writeInterfaceToken(DESCRIPTOR);
                    data.writeString(message);
                    remote.transact(TX_REPORT_FATAL_ERROR, data, reply, 0);
                    reply.readException();
                } finally {
                    reply.recycle();
                    data.recycle();
                }
            }

            @Override
            public void windowChanged(Surface surface) throws RemoteException {
                transactSurface(TX_WINDOW_CHANGED, surface);
            }

            @Override
            public void cursorWindowChanged(Surface surface) throws RemoteException {
                transactSurface(TX_CURSOR_WINDOW_CHANGED, surface);
            }

            private void transactSurface(int code, Surface surface) throws RemoteException {
                Parcel data = Parcel.obtain();
                Parcel reply = Parcel.obtain();
                try {
                    data.writeInterfaceToken(DESCRIPTOR);
                    if (surface == null) {
                        data.writeInt(0);
                    } else {
                        data.writeInt(1);
                        surface.writeToParcel(data, 0);
                    }
                    remote.transact(code, data, reply, 0);
                    reply.readException();
                } finally {
                    reply.recycle();
                    data.recycle();
                }
            }
        }
    }
}
