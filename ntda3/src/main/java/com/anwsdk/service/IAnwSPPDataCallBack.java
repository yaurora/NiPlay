package com.anwsdk.service;

import android.os.Binder;
import android.os.IBinder;
import android.os.IInterface;
import android.os.Parcel;
import android.os.RemoteException;

/* Copied from the stock AnwSdkService IAnwSPPDataCallBack contract. */
public interface IAnwSPPDataCallBack extends IInterface {
    void SPPDataIND(int index, byte[] data, int length) throws RemoteException;

    abstract class Stub extends Binder implements IAnwSPPDataCallBack {
        private static final String DESCRIPTOR = "com.anwsdk.service.IAnwSPPDataCallBack";
        static final int TRANSACTION_SPPDataIND = 1;

        public Stub() {
            attachInterface(this, DESCRIPTOR);
        }

        public static IAnwSPPDataCallBack asInterface(IBinder obj) {
            if (obj == null) {
                return null;
            }
            IInterface iin = obj.queryLocalInterface(DESCRIPTOR);
            if (iin != null && (iin instanceof IAnwSPPDataCallBack)) {
                return (IAnwSPPDataCallBack) iin;
            }
            return new Proxy(obj);
        }

        @Override
        public IBinder asBinder() {
            return this;
        }

        @Override
        public boolean onTransact(int code, Parcel data, Parcel reply, int flags) throws RemoteException {
            if (code == TRANSACTION_SPPDataIND) {
                data.enforceInterface(DESCRIPTOR);
                int index = data.readInt();
                byte[] bytes = data.createByteArray();
                int length = data.readInt();
                SPPDataIND(index, bytes, length);
                reply.writeNoException();
                return true;
            }
            if (code == INTERFACE_TRANSACTION) {
                reply.writeString(DESCRIPTOR);
                return true;
            }
            return super.onTransact(code, data, reply, flags);
        }

        private static class Proxy implements IAnwSPPDataCallBack {
            private final IBinder remote;

            Proxy(IBinder remote) {
                this.remote = remote;
            }

            @Override
            public IBinder asBinder() {
                return remote;
            }

            @Override
            public void SPPDataIND(int index, byte[] data, int length) throws RemoteException {
                Parcel dataOut = Parcel.obtain();
                Parcel reply = Parcel.obtain();
                try {
                    dataOut.writeInterfaceToken(DESCRIPTOR);
                    dataOut.writeInt(index);
                    dataOut.writeByteArray(data);
                    dataOut.writeInt(length);
                    remote.transact(TRANSACTION_SPPDataIND, dataOut, reply, 0);
                    reply.readException();
                } finally {
                    reply.recycle();
                    dataOut.recycle();
                }
            }
        }
    }
}
