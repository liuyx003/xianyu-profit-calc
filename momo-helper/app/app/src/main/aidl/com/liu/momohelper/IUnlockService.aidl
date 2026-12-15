package com.liu.momohelper;

// Shizuku UserService 接口（1.0.42）。
//
// 这个服务跑在 Shizuku 的特权进程里（shell uid 2000，和电脑上 adb shell 同权），
// 专门给助手在锁屏上输 PIN 用。接口收得极窄：只跑 /system/bin/input，不接受
// 任意命令；PIN 只以参数形式传进来，绝不写日志。
// destroy() 的 transaction code 16777114 是 Shizuku 服务端约定的（README：
// "The transaction code for that method is 16777115 (use 16777114 in aidl)"）。
interface IUnlockService {
    void destroy() = 16777114;

    // 跑一条 `input ...` 命令（args 不含 "input" 本身，如 ["keyevent","82"]）。
    // 返回 "exit=<code>|out=<stdout>|err=<stderr>"。
    String runInput(in String[] args) = 1;
}
