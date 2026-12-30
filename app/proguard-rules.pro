# R8 发布包保留规则。
#
# 应用没有按类名反射加载自己的类：反射只作用在 Android 平台类上
# （BluetoothDevice / SystemProperties / WifiP2pManager / 系统 WiFi 回调接口），
# 这些来自系统框架，不会被 R8 裁剪；清单里的组件由 AGP 自动保留。
#
# BouncyCastle 的 Ed25519 / X25519 轻量 API 被直接引用，不注册 JCA Provider；
# 忽略其对桌面 JDK 可选依赖的告警，避免发布构建因缺类告警失败。
-dontwarn org.bouncycastle.**
-dontwarn javax.naming.**
