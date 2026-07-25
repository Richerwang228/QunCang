# Telegram API 凭证配置

开发调试时，把项目根目录的 `telegram-secrets.properties.example` 复制为不纳入 Git 的 `telegram-secrets.properties`：

```properties
telegram.api_id=123456
telegram.api_hash=0123456789abcdef0123456789abcdef
```

也可以通过 `TELEGRAM_API_ID` 和 `TELEGRAM_API_HASH` 环境变量注入。Debug 构建在缺失凭证时会显示配置指引，不会崩溃；Release 构建则会立即失败，避免生成无法登录的 APK。

Release 门禁会要求 `api_id` 是正整数，`api_hash` 是恰好 32 位大写或小写十六进制字符。模板占位值不能通过 Release 构建。上面的值只是格式示例，不是可用凭据。

`api_hash`、Telegram 验证码和 2FA 密码都是秘密：不要粘贴到聊天、Issue、构建日志或提交中。

`api_hash` 会被编译进 APK，有能力拆包的人可以提取它。它不是设备密钥，不能用于保护用户数据，也不应当作可以在客户端中完全保密的值。真正的本地数据保护必须使用每台设备独立生成的加密密钥。
