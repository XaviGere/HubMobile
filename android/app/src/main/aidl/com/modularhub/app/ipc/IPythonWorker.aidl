package com.modularhub.app.ipc;

import com.modularhub.app.ipc.ICoreCallback;

interface IPythonWorker {
    void attach(ICoreCallback cb);
    void startScript(int pid, String moduleId, String scriptPath, String argsJson, String configJson);
    void cancelScript(int pid);
    void interruptScript(int pid);
    int getProcessPid();
}
