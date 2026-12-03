package io.github.ming.recentsguard;

import android.os.Binder;
import android.os.IBinder;
import android.os.Parcel;
import android.os.RemoteException;

/** ITaskService 的客户端与服务端共用的 Stub / Proxy 实现。 */
public abstract class TaskServiceStub extends Binder implements ITaskService {

    public TaskServiceStub() {
        attachInterface(this, DESCRIPTOR);
    }

    public static ITaskService asInterface(IBinder b) {
        if (b == null) return null;
        android.os.IInterface i = b.queryLocalInterface(DESCRIPTOR);
        if (i instanceof ITaskService) return (ITaskService) i;
        return new Proxy(b);
    }

    @Override
    public IBinder asBinder() {
        return this;
    }

    @Override
    public boolean onTransact(int code, Parcel data, Parcel reply, int flags)
            throws RemoteException {
        switch (code) {
            case INTERFACE_TRANSACTION:
                reply.writeString(DESCRIPTOR);
                return true;
            case TRANSACTION_setExcluded: {
                data.enforceInterface(DESCRIPTOR);
                int taskId = data.readInt();
                boolean exclude = data.readInt() != 0;
                int r = setExcluded(taskId, exclude);
                reply.writeNoException();
                reply.writeInt(r);
                return true;
            }
            case TRANSACTION_probe: {
                data.enforceInterface(DESCRIPTOR);
                int r = probe();
                reply.writeNoException();
                reply.writeInt(r);
                return true;
            }
            case TRANSACTION_listTasks: {
                data.enforceInterface(DESCRIPTOR);
                String r = listTasks();
                reply.writeNoException();
                reply.writeString(r);
                return true;
            }
            case TRANSACTION_listProcesses: {
                data.enforceInterface(DESCRIPTOR);
                String r = listProcesses();
                reply.writeNoException();
                reply.writeString(r);
                return true;
            }
        }
        return super.onTransact(code, data, reply, flags);
    }

    /** 客户端代理。 */
    static final class Proxy implements ITaskService {
        private final IBinder remote;

        Proxy(IBinder remote) {
            this.remote = remote;
        }

        @Override
        public IBinder asBinder() {
            return remote;
        }

        private Parcel transact(int code, Parcel data) throws RemoteException {
            Parcel r = Parcel.obtain();
            try {
                remote.transact(code, data, r, 0);
                r.readException();
                return r;
            } finally {
                data.recycle();
            }
        }

        @Override
        public int setExcluded(int taskId, boolean exclude) throws RemoteException {
            Parcel d = Parcel.obtain();
            d.writeInterfaceToken(DESCRIPTOR);
            d.writeInt(taskId);
            d.writeInt(exclude ? 1 : 0);
            Parcel r = transact(TRANSACTION_setExcluded, d);
            try {
                return r.readInt();
            } finally {
                r.recycle();
            }
        }

        @Override
        public int probe() throws RemoteException {
            Parcel d = Parcel.obtain();
            d.writeInterfaceToken(DESCRIPTOR);
            Parcel r = transact(TRANSACTION_probe, d);
            try {
                return r.readInt();
            } finally {
                r.recycle();
            }
        }

        @Override
        public String listTasks() throws RemoteException {
            Parcel d = Parcel.obtain();
            d.writeInterfaceToken(DESCRIPTOR);
            Parcel r = transact(TRANSACTION_listTasks, d);
            try {
                return r.readString();
            } finally {
                r.recycle();
            }
        }

        @Override
        public String listProcesses() throws RemoteException {
            Parcel d = Parcel.obtain();
            d.writeInterfaceToken(DESCRIPTOR);
            Parcel r = transact(TRANSACTION_listProcesses, d);
            try {
                return r.readString();
            } finally {
                r.recycle();
            }
        }
    }
}
