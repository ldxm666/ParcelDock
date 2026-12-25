<div align="center">

# ParcelDock（取件码助手）

**一站式快递取件码聚合、双通道出库条码、离线截屏识码与系统级灵动岛助手**

[![Release](https://img.shields.io/github/v/release/ldxm666/ParcelDock?style=flat-square&color=2ea44f&label=version)](https://github.com/ldxm666/ParcelDock/releases/latest)
[![Android](https://img.shields.io/badge/Android-9.0%2B-3DDC84?style=flat-square&logo=android&logoColor=white)](https://github.com/ldxm666/ParcelDock/releases)
[![libxposed](https://img.shields.io/badge/libxposed-API%20102-0969da?style=flat-square)](https://github.com/libxposed/api)
[![LSPosed Repo](https://img.shields.io/badge/LSPosed-Modules%20Repo-8A2BE2?style=flat-square)](https://modules.lsposed.org/module/io.github.ldxm666.parceldock)
[![License](https://img.shields.io/badge/license-GPL--3.0--or--later-blue?style=flat-square)](LICENSE)

</div>

---

## 简介

**ParcelDock（取件码助手）** 是一款专为 Android 打造的极简快递取件工具，可将 **拼多多、菜鸟、京东快递与抖音商城** 的取件码、驿站信息、物流状态与出库条形码统一收敛到清爽的一屏之中。所有数据**仅保存在本机**，支持多账号 H5 内置登录切换、免登录自动同步、亲友绑定手机号查取、悬浮窗离线识码以及系统级灵动岛/超级岛快捷出库，让你在驿站门口不用反复切换多个 App。

---

## 核心功能

### 1. 常驻双通道出库条形码（菜鸟 ⇄ 拼多多独立分离）
- **首页顶部常驻**：无需点开单个包裹即可一键出示条形码，随时扫码出库。
- **双通道严格区分**：**菜鸟出库（原生 `CS80`）**与**拼多多出库（原生 `dd`）**互不混用，切换账号时自动联动对应渠道，严格过滤失效或过期的历史旧码。
- **无后台离线自动续码**：菜鸟出库码优先展示实时在线 `CS80` 码，关闭菜鸟后台后自动切换并每 10 分钟离线轮换有效 `CS80` 码（支持长达 14 天无后台运行），并支持悬浮球「识别原码」快捷导入；拼多多通道自动同步并续期身份码。
- **扫码枪级高清条码 + 90° 横屏放大**：采用标准 Code 128 Auto（B+C 自动压缩）与物理整数像素对齐渲染，杜绝亚像素模糊；点击条码进入 100% 提亮全屏模式，支持一键切换 **90° 横屏放大**，大幅提升驿站扫码枪识别率。

### 2. 四平台多账号聚合、全自动同步与防重复清理
- **四大平台统一收纳**：支持 **菜鸟 / 淘宝、拼多多、京东快递、抖音商城** 多账号管理与后台全自动同步；其中**拼多多优先通过同会话自动同步（不产生第二设备登录，避免顶号）**，开启后无需逐条点开快递详情页即可自动补齐完整物流、驿站信息与取件码，H5 登录仅作备用入口；四大平台 H5 登录相互使用独立会话容器，切号与清除登录互不干扰。
- **菜鸟驿站全场景识码与跨平台联动**：全面覆盖菜鸟各类待取件卡片与驿站到达提醒，同时自动联动同步拼多多 / 京东 / 抖音包裹在菜鸟驿站的到站待取与签收状态，减少漏码与状态滞后。
- **全格式取件码精准提取**：支持常规横杠码、纯数字码、空格分组快递柜码（如丰巢 `8472 9103`）、带括号/件数备注及物流轨迹正文中的取件码自动识别与规范化。
- **三态清晰分组与跨平台防重复**：按 **未取件（红）→ 运输中（蓝）→ 已取件（绿）** 自动归类，支持跨平台同运单/同取件码智能合并去重，以及一键搜索（取件码 / 驿站 / 运单号 / 手机尾号）。
- **状态稳定不回跳**：包裹状态正向流转并在多平台间自动同步已签收状态，避免已取件与待取件反复横跳；详情页支持一键「标记已取件 / 恢复待取件」。
- **时效自动清理与防回流**：
  - 自动过滤超过 **30 天** 的历史包裹，不堆砌旧记录；
  - 已取件记录默认保留 **3 天后自动清理**，首页、详情页与「我的」页均提供**一键手动清理**；
  - 已清理或已取走的包裹会记录跨平台防回流标记，后续自动同步、Hook 捕获或截屏识码均不会再重复录入（仅未签收的待取件/在途包裹正常更新）。

### 3. 绑定手机号取件（帮亲友查取包裹）
- 在 **「我的 → 绑定手机号取件」** 中统一管理拼多多与菜鸟账号下的绑定手机号。
- 支持查看已绑定号码列表、添加/修改备注、设为常用、解绑号码、验证码绑定新手机号，以及一键同步绑定号码名下的驿站包裹。

### 4. 悬浮窗本机离线截屏识码
- 在任意短信、微信、快递柜或小程序页面点击屏幕边缘悬浮球，**自动隐藏悬浮球并截取当前画面**，本机离线识别其中的**取件码、快递单号**、驿站名称与状态并自动收纳进列表。
- **精准防误判过滤**：严格过滤日期时间、客服/座机号、满减价格、门牌地址、订单编号及登录/银行验证码短信，避免无关短横线数字被误识别为取件码；与拼多多/菜鸟同步到同一包裹时自动去重并追踪取件状态。
- **纯本机离线 OCR**：识别完全在手机本地完成，**绝不上传任何屏幕截图**。

### 5. 系统级灵动岛 / 超级岛（全量多码 + 岛内快捷出库）
- **折叠态胶囊**：单件待取直接展示完整取件码，多件待取简洁展示 **`N件待取`**。
- **展开态全量陈列**：点开灵动岛即可逐行查看**全部待取件取件码**（按平台色点区分菜鸟 / 拼多多 / 京东快递 / 抖音商城 / 截屏识码，附带驿站与快递公司名称）。
- **岛内一键亮出库码**：展开卡片底部直接提供 **`菜鸟出库码`**、**`拼多多出库码`** 与 **`复制码 / 全部`** 按钮；点击出库码无需进入完整 App，直接在当前界面或桌面弹出 **100% 提亮半透明快捷出库码弹窗**，支持双通道切换、待取清单点码复制及 **`✓ 已取`** 打卡（全部取完后灵动岛自动收起）。
- **广泛兼容**：优先适配 Android 16 原生实时更新（小米 HyperOS 3.0 可免白名单原生上超级岛），同时兼容 ColorOS 流体云与 HyperOS 焦点协议，其余 Android 9–15 设备自动平滑降级为多码标准通知。

---

## 功能界面预览

> 以下均为**演示样例数据**界面预览，不含任何真实账号或个人隐私信息。

<table>
  <tr>
    <td align="center" width="33%">
      <img src="https://raw.githubusercontent.com/ldxm666/ParcelDock/main/docs/showcase/home.png" alt="首页总览" width="240" /><br />
      <b>首页总览与双通道出库码</b><br />
      <sub>顶部常驻出库条码 · 账号筛选 · 三态分组</sub>
    </td>
    <td align="center" width="33%">
      <img src="https://raw.githubusercontent.com/ldxm666/ParcelDock/main/docs/showcase/island_expanded.png" alt="灵动岛展开多码" width="240" /><br />
      <b>灵动岛展开陈列全部取件码</b><br />
      <sub>平台色点区分 · 底部直达双通道出库码</sub>
    </td>
    <td align="center" width="33%">
      <img src="https://raw.githubusercontent.com/ldxm666/ParcelDock/main/docs/showcase/island_outbound.png" alt="岛内快捷出库码" width="240" /><br />
      <b>岛内一键弹出 100% 提亮出库码</b><br />
      <sub>无需进主界面 · 附带待取清单与已取打卡</sub>
    </td>
  </tr>
  <tr>
    <td align="center" width="33%">
      <img src="https://raw.githubusercontent.com/ldxm666/ParcelDock/main/docs/showcase/detail.png" alt="包裹详情" width="240" /><br />
      <b>包裹详情与状态操作</b><br />
      <sub>大号取件码 · 一键复制 · 标记已取件</sub>
    </td>
    <td align="center" width="33%">
      <img src="https://raw.githubusercontent.com/ldxm666/ParcelDock/main/docs/showcase/mine.png" alt="我的页面" width="240" /><br />
      <b>我的页面与统一设置</b><br />
      <sub>悬浮识码 · 灵动岛 · 账号与绑定手机号管理</sub>
    </td>
    <td align="center" width="33%">
      <img src="https://raw.githubusercontent.com/ldxm666/ParcelDock/main/docs/showcase/island_pill.png" alt="灵动岛胶囊态" width="240" /><br />
      <b>灵动岛桌面胶囊态</b><br />
      <sub>随时掌握待取件数量 · 轻点即展开</sub>
    </td>
  </tr>
</table>

---

## 安装与使用

### 系统要求
- **Android 9.0 及以上**（`arm64-v8a`）
- 菜鸟、拼多多、京东快递与抖音商城均支持直接在模块「我的」页通过内置 H5 登录同步；如需免登录自动采集拼多多 / 菜鸟包裹，可配合支持 **libxposed API 102** 的框架（如 LSPosed）使用。

### 快速上手
1. 前往 [Releases](https://github.com/ldxm666/ParcelDock/releases) 或 [LSPosed 模块仓库](https://modules.lsposed.org/module/io.github.ldxm666.parceldock) 下载安装 `ParcelDock` 最新版 APK。
2. 如使用自动同步模式，在 LSPosed 管理器中启用 **取件码助手（`io.github.ldxm666.parceldock`）**，勾选作用域：
   - 拼多多（`com.xunmeng.pinduoduo`）
   - 菜鸟（`com.cainiao.wireless`）
3. 打开 **取件码助手**，在 **「我的」** 页面按需开启与登录：
   - **拼多多 Hook 同会话同步（推荐）**：启用模块作用域后直接打开拼多多 App 即可自动同步包裹、取件码与出库码，避免多设备登录顶号；同时保留备用 H5 登录入口
   - **菜鸟 / 京东快递 / 抖音商城多账号登录**：独立会话隔离，支持多账号切换与后台自动同步；菜鸟打开一次出库码页后即可实现无后台离线自动续码
   - **待取件上岛提醒**（需授予通知权限；Android 16 建议在系统「实时更新」中允许显示）
   - **悬浮窗截屏识码**（首次使用需授予悬浮窗与屏幕截取权限，支持一键识取件码与菜鸟原码）
   - **绑定手机号取件**（已登录拼多多 / 菜鸟后即可直接管理亲友手机号）
4. 打开一次拼多多或菜鸟（或在「我的」页完成各平台 H5 登录），取件码、物流状态与双通道出库条码即会自动同步。

---

## 隐私与开源声明

- **本地优先，零上报**：所有账号凭证、取件码、驿站信息与离线 OCR 识别结果均仅存储在你的设备本地数据库中，不会上传至任何第三方服务器。
- 本项目基于 [GPL-3.0-or-later](LICENSE) 协议开源。第三方快递平台名称与商标均归各自权利人所有，请遵守对应平台的服务条款合理使用。

---

## Star 趋势

<div align="center">

[![Star History Chart](https://api.star-history.com/svg?repos=ldxm666/ParcelDock&type=Date)](https://star-history.com/#ldxm666/ParcelDock&Date)

</div>
