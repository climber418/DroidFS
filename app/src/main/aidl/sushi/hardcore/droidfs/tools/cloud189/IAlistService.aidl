// IAlistService controls the embedded AList engine in a dedicated process.
package sushi.hardcore.droidfs.tools.cloud189;

interface IAlistService {
    void setConfigData(String dataDir);
    int initEngine();
    int setHttpListen(String address, long port);
    int setAdminPassword(String password);
    String adminUser();
    int addStorage(String storageJson);
    void startEngine();
    boolean isRunning();
    int shutdownEngine(long timeoutMs);
    String logs();
}
