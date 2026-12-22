# AC822X 外接蓝牙个人测试

使用 [BlueKitchen BTstack v1.6.2](https://github.com/bluekitchen/btstack/tree/565100c1cae73dc1c5f9b239953dbdd14ae283d3) 和 Zig 0.13 编译独立 ARM 程序，目标为 Android 4.2.2 车机。BTstack 许可限个人非商业用途，使用和再分发前请阅读其[完整许可](https://github.com/bluekitchen/btstack/blob/565100c1cae73dc1c5f9b239953dbdd14ae283d3/LICENSE)。仓库不包含 BTstack 源码、编译出的程序或配对数据。

在仓库根目录执行以下命令，将参数替换为本地路径。构建脚本核对 BTstack 的版本提交。

```powershell
New-Item -ItemType Directory -Force app/src/main/assets
python tools/csr-radio/build.py C:/src/btstack C:/tools/zig/zig.exe app/src/main/assets/csr-radio
Copy-Item C:/src/btstack/LICENSE app/src/main/assets/BTstack-LICENSE.txt
```

打包时同时包含上述两个文件和平台的 haokeusb 本地库。应用通过 Android USB 授权取得控制器文件描述符，并通过校验进程 UID 的本机套接字传递给辅助程序。扫码时分别监听 RFCOMM 7、8。主动回连时查询手机的 FE35 服务并按 HiCar 给出的认证通道连接，保留 HiCar 的身份验证。

外接适配器只保留最近一对经过用户确认的蓝牙绑定，按控制器和手机地址匹配。文件位于应用私有目录，卸载或清除数据会删除它。更换设备须重新配对。排查问题时只导出诊断日志，勿复制或发布应用数据目录。

启动时自动尝试最多三次。退出连接后不会在当前页面立即再次拨号。此功能依赖系统对 USB 默认应用及开机广播的支持。手机要求关闭个人热点、解锁或重新授权时仍需按系统提示操作。
