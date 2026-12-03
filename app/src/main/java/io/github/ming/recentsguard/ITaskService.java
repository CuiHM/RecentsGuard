package io.github.ming.recentsguard;

import android.os.IBinder;
import android.os.IInterface;
import android.os.Parcel;
import android.os.RemoteException;

/**
 * 与 shell 侧 UserService 通信的接口。手写 Parcelable 协议，
 * 避免引入 AIDL 编译步骤（本项目不用 Gradle）。
 */
public interface ITaskService extends IInterface {

    String DESCRIPTOR = "io.github.ming.recentsguard.ITaskService";

    int TRANSACTION_setExcluded = IBinder.FIRST_CALL_TRANSACTION;
    int TRANSACTION_probe = IBinder.FIRST_CALL_TRANSACTION + 1;
    int TRANSACTION_listTasks = IBinder.FIRST_CALL_TRANSACTION + 2;
    int TRANSACTION_listProcesses = IBinder.FIRST_CALL_TRANSACTION + 3;

    /** @return TaskApi.OK / NOT_SUPPORTED / FAILED */
    int setExcluded(int taskId, boolean exclude) throws RemoteException;

    /** 探测私有 API 是否存在：OK 表示存在。 */
    int probe() throws RemoteException;

    /** 返回 dumpsys activity recents 原始输出。 */
    String listTasks() throws RemoteException;

    /** 返回 dumpsys activity processes 原始输出。 */
    String listProcesses() throws RemoteException;
}
