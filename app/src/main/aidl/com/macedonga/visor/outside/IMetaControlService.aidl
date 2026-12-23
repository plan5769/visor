package com.macedonga.visor.outside;

interface IMetaControlService {
    void destroy() = 16777114;
    int forceStopPackage(String pkg) = 1;
    int setPackageEnabled(String pkg, boolean enabled) = 2;
    boolean isPackageEnabled(String pkg) = 3;
}
