package com.termux.x11;

import android.os.Binder;
import android.os.IBinder;
import android.os.IInterface;
import android.os.Parcel;
import android.os.RemoteException;

/**
 * Hand-written replacement for `IRemoteCmdImterface.aidl`; see
 * [ICmdEntryInterface] for why the IDL compiler is not used.
 */
public interface IRemoteCmdImterface extends IInterface {
    void exit(int code, String output) throws RemoteException;

    abstract class Stub extends Binder implements IRemoteCmdImterface {
        private static final String DESCRIPTOR = "com.termux.x11.IRemoteCmdImterface";
        private static final int TX_EXIT = 1;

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
            if (code == TX_EXIT) {
                data.enforceInterface(DESCRIPTOR);
                exit(data.readInt(), data.readString());
                reply.writeNoException();
                return true;
            }
            return super.onTransact(code, data, reply, flags);
        }

        public static IRemoteCmdImterface asInterface(IBinder obj) {
            if (obj == null) return null;
            IInterface local = obj.queryLocalInterface(DESCRIPTOR);
            if (local instanceof IRemoteCmdImterface) return (IRemoteCmdImterface) local;
            return new Proxy(obj);
        }

        private static class Proxy implements IRemoteCmdImterface {
            private final IBinder remote;

            Proxy(IBinder remote) {
                this.remote = remote;
            }

            @Override
            public IBinder asBinder() {
                return remote;
            }

            @Override
            public void exit(int code, String output) throws RemoteException {
                Parcel data = Parcel.obtain();
                Parcel reply = Parcel.obtain();
                try {
                    data.writeInterfaceToken(DESCRIPTOR);
                    data.writeInt(code);
                    data.writeString(output);
                    remote.transact(TX_EXIT, data, reply, 0);
                    reply.readException();
                } finally {
                    reply.recycle();
                    data.recycle();
                }
            }
        }
    }
}
