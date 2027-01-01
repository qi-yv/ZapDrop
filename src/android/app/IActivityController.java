package android.app;

import android.content.Intent;
import android.os.RemoteException;

public interface IActivityController {
    boolean activityStarting(Intent intent, String pkg) throws RemoteException;

    boolean activityResuming(String pkg) throws RemoteException;

    boolean appCrashed(String processName, int pid, String shortMsg, String longMsg, long timeMillis, String stackTrace) throws RemoteException;

    int appEarlyNotResponding(String processName, int pid, String annotation) throws RemoteException;

    int appNotResponding(String processName, int pid, String processStats) throws RemoteException;

    int systemNotResponding(String msg) throws RemoteException;
}