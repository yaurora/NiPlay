package com.anwsdk.service;

import android.os.Binder;
import android.os.IBinder;
import android.os.IInterface;
import android.os.Parcel;
import android.os.RemoteException;

/*
 * Copied from the P350 AnwSdkService contract. Firmware evidence:
 * /tmp/usbrev/sys/sm_AnwSdkService_classes/com/anwsdk/service/IAnwSocketDataCallBack$Stub$Proxy.smali
 * writes transaction 1 as interface token + int index + byte[] data + int length, synchronously
 * reads the reply exception; the adjacent Stub.smali dispatches the same order and writes no exception.
 */
public interface IAnwSocketDataCallBack extends IInterface {
    void SocketDataIND(int index, byte[] data, int length) throws RemoteException;

    abstract class Stub extends Binder implements IAnwSocketDataCallBack {
        private static final String DESCRIPTOR = "com.anwsdk.service.IAnwSocketDataCallBack";
        static final int TRANSACTION_SocketDataIND = 1;

        public Stub() {
            attachInterface(this, DESCRIPTOR);
        }

        public static IAnwSocketDataCallBack asInterface(IBinder obj) {
            if (obj == null) {
                return null;
            }
            IInterface iin = obj.queryLocalInterface(DESCRIPTOR);
            if (iin != null && (iin instanceof IAnwSocketDataCallBack)) {
                return (IAnwSocketDataCallBack) iin;
            }
            return new Proxy(obj);
        }

        @Override
        public IBinder asBinder() {
            return this;
        }

        @Override
        public boolean onTransact(int code, Parcel data, Parcel reply, int flags) throws RemoteException {
            if (code == TRANSACTION_SocketDataIND) {
                data.enforceInterface(DESCRIPTOR);
                int index = data.readInt();
                byte[] bytes = data.createByteArray();
                int length = data.readInt();
                SocketDataIND(index, bytes, length);
                reply.writeNoException();
                return true;
            }
            if (code == INTERFACE_TRANSACTION) {
                reply.writeString(DESCRIPTOR);
                return true;
            }
            return super.onTransact(code, data, reply, flags);
        }

        private static class Proxy implements IAnwSocketDataCallBack {
            private final IBinder remote;

            Proxy(IBinder remote) {
                this.remote = remote;
            }

            @Override
            public IBinder asBinder() {
                return remote;
            }

            @Override
            public void SocketDataIND(int index, byte[] data, int length) throws RemoteException {
                Parcel dataOut = Parcel.obtain();
                Parcel reply = Parcel.obtain();
                try {
                    dataOut.writeInterfaceToken(DESCRIPTOR);
                    dataOut.writeInt(index);
                    dataOut.writeByteArray(data);
                    dataOut.writeInt(length);
                    remote.transact(TRANSACTION_SocketDataIND, dataOut, reply, 0);
                    reply.readException();
                } finally {
                    reply.recycle();
                    dataOut.recycle();
                }
            }
        }
    }
}
