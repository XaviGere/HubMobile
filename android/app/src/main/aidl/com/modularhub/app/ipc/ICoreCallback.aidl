package com.modularhub.app.ipc;

interface ICoreCallback {
    oneway void onLog(int pid, String level, long tsMillis, String msg);
    oneway void onState(int pid, String state, String detail);
    String syscall(int pid, String requestJson);
}
