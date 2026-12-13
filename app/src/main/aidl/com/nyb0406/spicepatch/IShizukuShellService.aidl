package com.nyb0406.spicepatch;

interface IShizukuShellService {
    int runCommand(String command) = 1;
    void destroy() = 16777114;
}
