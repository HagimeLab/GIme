# GIme 字幕模型（v1.1.8 测试标记）

这里是 APP 内「设置 → 字幕模型」下载通道对应的模型清单。当前项目只支持 **X-ASR**，
不再提供其他模型入口。模型二进制**不进 git 对象**
（160MB 的 onnx 会把仓库撑大），实际文件挂在仓库的
[v1.1.8 Release 资产](https://github.com/HagimeLab/GIme/releases/tag/v1.1.8) 上，
APP 通过 GitHub API 的 release asset 端点下载（带 `Accept: application/octet-stream`，
302 到 CDN，支持 206 Range 断点续传）。

| id | 名称 | 特点 | 字节数 | 下载端点（仓库位置） | sha256 |
|---|---|---|---|---|---|
| `xasr` | X-ASR 中英大模型 | 480ms，160MB，带标点 | 167043993 | https://api.github.com/repos/HagimeLab/GIme/releases/assets/723187192 | `4d7e22bc534175fe8f2723901e11ed7a9dd6af2afe9c1cb6b8389be538220935` |

## 下载与解压

- 请求头：`Accept: application/octet-stream`（否则 API 返回的是 JSON 元数据，不是二进制）。
- 支持 `Range: bytes=<start>-`，APP 内做了断点续传。
- zip 内是平铺的模型文件，解压到 APP 私有目录 `files/asr/xasr/`：
  - `encoder-epoch-99-avg-1.int8.onnx`
  - `decoder-epoch-99-avg-1.onnx`（刻意用 fp32；int8 decoder 精度损失明显）
  - `joiner-epoch-99-avg-1.int8.onnx`
  - `tokens.txt`
- 模型包文件名：`gime-asr-xasr-480ms-int8.zip`。

## 关于本标记

- **仅用于测试**：不含安装包（APK），也没有改动 `release/latest.json`（仍为 1.1.7）。
- 本 Release 是 **prerelease**，不会被 `/releases/latest` 返回，因此不会触发 APP 内版本更新通知。
- 模型随用随下，APK 不再内置模型权重。