# 问题分析：AE 终端里打完筛选词后，F9 不能立刻呼出探针面板

**分支**：`main`（1.21.1 / NeoForge 21.1.x，AE2 19.x）
**状态**：已按 7.1（焦点快照）+ 7.2（TTL 60→10）在 `main` / `1.20.1-neo` / `1.18.2-forge` / `1.16.5-forge` 四条线落地；`1.12.2-forge` 无第 3 层，无需改动（见第十三节）。
**症状**：打开 AE 终端 → 在搜索框输入筛选文本 → 按 F9，面板不弹；要反复按很多下（或等一下）才出来。
**结论（第 2 版，已按"聚焦时让路是设计取舍"重定范围）**：

- 第 1 层（有文本框聚焦就不抢键）**保留原样**，它是刻意设计：热键可能是 `i` / `]` 这类**能打字的键**，抢键就等于让玩家搜不了带 `i` 的东西。
- 真正的缺陷是**第 3 层（`lastCharConsumed` + 60 tick 时效窗口）**：它是个纯计时器，只知道"刚才有字符被吃掉了"，**不知道那个输入框已经失焦**。于是搜索框失焦（按 Enter）之后，快捷键还要再被压 3 秒——这才是"要按很多下才行"的来源。
- 修法：把第 3 层从"纯计时"改成"**焦点快照 + 短时效**"——焦点一变（失焦 / 焦点转到别的控件）就立刻放行；只有"焦点根本没动、字符还在被吃"（JEI / REI / EMI 那种看不见焦点的浮层搜索框）才继续拦。

---

## 一、结论速览

| 级别 | 环节 | 机制 | 处置 |
|---|---|---|---|
| **症状 A（保留）** | 第 1 层：有文本框聚焦 | AE 搜索框是标准 `EditBox`、在 `Screen.children()` 里，聚焦即"正在打字" | **不改**。玩家认可：能打字的键必须让路给搜索框 |
| **P0 主因（要修）** | 第 3 层 + `CONSUMED_CHAR_TTL = 60` | 字符被搜索框吃掉 → `CharacterTyped.Post` 永不发出 → 布尔量长期 `true`；唯一解禁条件是"最后一个字符之后 3 秒" | 换成 **焦点快照** 判据 + TTL 降到 10 tick |
| 放大 A（建议顺手修） | `KeyBindings` 开关语义 + 5 tick 去抖 | 面板开着时 F9 = 收起；250 ms 内的重复按键被 `cancel` | 去抖分支改为"只忽略、不 cancel"；开关语义保留 |
| 放大 B（不改，仅解释） | AE2 自己吞键 | `AETextField#keyPressed` 聚焦时对除 ESC/TAB 外所有键返回 `true` | 说明"被拦时毫无反馈"的观感来源，不必动 |

一句话时序（修复前）：**打字 → F9（层 1 拦，合理）→ 按 Enter 失焦 → F9（层 3 还要拦 3 秒，**不合理**）→ 3 秒后 F9（终于开了）→ 再按一下（开关语义把它关了）**。

一句话时序（修复后）：**打字 → F9（层 1 拦，合理）→ 按 Enter 失焦 → F9（焦点快照已变 ⇒ 当帧放行，面板立刻弹出）**。

---

## 二、代码路径（现状）

```136:158:src/main/java/com/jessetech/logiscope/bind/KeyBindings.java
    public static void onScreenKeyPressed(ScreenEvent.KeyPressed.Pre event) {
        if (!OPEN_SCOPE.matches(event.getKeyCode(), event.getScanCode())) {
            return;
        }
        ...
        // 连发去抖：同一个按键动作 5 tick（=0.25 秒）内只认一次
        long now = LogiScopeMod.probes().currentTick();
        if (now - lastHotkeyTick < REPEAT_GUARD_TICKS) {
            event.setCanceled(true);
            return;
        }

        Screen screen = event.getScreen();

        // 正在打字就别抢键 // 判定逻辑单独放在 TextInputGuard（三层守卫，含 JEI 搜索框探针）
        if (TextInputGuard.isTypingNow(screen)) {
            return;                       // ← 层 1 / 层 3 都在这里生效
        }
```

```93:95:src/main/java/com/jessetech/logiscope/bind/TextInputGuard.java
    /** 玩家此刻是不是在打字？是的话快捷键要让路。 */
    public static boolean isTypingNow(@Nullable Screen screen) {
        return hasVanillaTextFocus(screen) || JeiSearchProbe.hasKeyboardFocus() || lastCharWasConsumed();
    }
```

```138:143:src/main/java/com/jessetech/logiscope/bind/TextInputGuard.java
    private static boolean lastCharWasConsumed() {
        if (!lastCharConsumed) {
            return false;
        }
        return LogiScopeMod.probes().currentTick() - lastCharTick <= CONSUMED_CHAR_TTL;   // 60 tick = 3 秒
    }
```

注意 `lastCharWasConsumed()` 里**只有时间和一个布尔量，没有任何"焦点还在不在输入框里"的信息**——这就是本问题的全部来源。

---

## 三、层 1 命中是设计行为（保留，不改）

用来对照的背景事实（仍然有用，因为它是"为什么第 3 层不可信"的前提）：

### 3.1 第 1 层是怎么判定的

```104:132:src/main/java/com/jessetech/logiscope/bind/TextInputGuard.java
    private static boolean hasVanillaTextFocus(@Nullable Screen screen) {
        if (screen == null) {
            return false;
        }
        if (isTextLike(screen.getFocused())) {
            return true;
        }
        for (GuiEventListener child : screen.children()) {
            if (child instanceof AbstractWidget widget && widget.isFocused() && isTextLike(child)) {
                return true;
            }
        }
        return false;
    }
```

### 3.2 AE2 19.2.17 的搜索框正好命中判据

在 `1.21.1-NeoForge` 实例的 `appliedenergistics2-19.2.17.jar` 上反编译核对（`javap -p -c`）：

| 事实 | 证据 |
|---|---|
| 搜索框是 `AETextField`，**继承 `EditBox`** | `appeng.client.gui.widgets.AETextField extends net.minecraft.client.gui.components.EditBox` |
| 它**确实在 `screen.children()` 里**（不是 JEI 那种自管输入的浮层框） | `MEStorageScreen.<init>` → `WidgetContainer.addTextField("search")` → `AEBaseScreen.init()` 里 `WidgetContainer.populateScreen(this::addRenderableWidget, ...)`（`lambda$init$1` 就是 `addRenderableWidget`） |
| 能往里打字 ⇒ 必然聚焦 | `EditBox#charTyped` 前置条件 `canConsumeInput()` 含 `isFocused()` |
| **按 Enter 会同时失焦两处焦点** | `MEStorageScreen.keyPressed`：`if (searchField.isFocused() && keyCode == 257) { searchField.setFocused(false); setFocused(null); return true; }` |

**结论**：聚焦期间层 1 命中、F9 被拦——符合设计意图，**本次不动**。
按 Enter 之后 `screen.getFocused() == null`、`searchField.isFocused() == false` ⇒ 层 1 立刻放行。此时拦住玩家的只有第 3 层。

> 本实例 `config/ae2-client.toml` 里 `autoFocusSearch = false`，所以打开终端不会自动聚焦；必须先点一下搜索框才踩得到这条路径（与"输入文本筛选后"完全吻合）。

---

## 四、主因：第 3 层不知道"框已经失焦了"

### 4.1 机制

```78:86:src/main/java/com/jessetech/logiscope/bind/TextInputGuard.java
    public static void onCharTypedPre(ScreenEvent.CharacterTyped.Pre event) {
        lastCharConsumed = true;
        lastCharTick = LogiScopeMod.probes().currentTick();
    }

    public static void onCharTypedPost(ScreenEvent.CharacterTyped.Post event) {
        // Post 发出来了 = 这个字符没有人接手
        lastCharConsumed = false;
    }
```

`KeyboardHandler` 的补丁（NeoForge 21.1 `ClientHooks#onScreenCharTypedPre/Post`）确实是这个配对结构：

```
onScreenCharTypedPre(...)   → 发 Pre
screen.charTyped(...)       → 返回 true 就不发 Post
onScreenCharTypedPost(...)  → 只有"没人接手"才发
```

AE 终端里 `MEStorageScreen#charTyped` → `super.charTyped` → `Screen#charTyped` → 派发给 children → **`AETextField`（EditBox）吃掉字符并返回 `true`**，于是 `Post` 永不触发，`lastCharConsumed` 停在 `true`。

### 4.2 为什么它是"3 秒死区"而不是"跟着焦点走"

- 清掉这个布尔量只有一条路：来一个**没被吃掉的字符事件**。F9 不产生字符 ⇒ **按键本身无法让它自愈**。
- 唯一解禁条件退化成 `currentTick() - lastCharTick > 60`，即**最后一个字符之后 3 秒**。
- 每敲一个字符都会刷新 `lastCharTick`，而 **Enter 不刷新、也不清除** ⇒ "打完最后一个字母 → 按 Enter 结束筛选 → 立刻按 F9"这条最自然的动作，恰好落进最坏时序。
- 文档里它被记成"刚打完字要多按一次"（`docs/PROGRESS.md:469`、`docs/NEXT-ROUND-DRAFT.md:31`），但在 60 tick 的窗口下退化成"要多按十几下"。

### 4.3 同一个根因的第二个可见症状（交叉验证用）

面板自己也有筛选框，走 `ScopeScreen#charTyped`（自己实现、自己吃字符，`ScopeScreen.java:4256-4288`）：

- 在**选格页/根页筛选框**打完字，紧接着按 F9 收面板 ⇒ 也会被锁 3 秒。
- 与 `docs/VERIFY.md:204`（G6「筛选框聚焦时敲面板快捷键 → 快捷键不触发」）的设计意图一致；**焦点收起后同样应该立刻可用**，第 7.5 节处理。

---

## 五、放大因素

### 5.1 开关语义 + 250 ms 去抖

```146:166:src/main/java/com/jessetech/logiscope/bind/KeyBindings.java
        if (now - lastHotkeyTick < REPEAT_GUARD_TICKS) {      // 5 tick
            event.setCanceled(true);                          // ← 连"忽略"都取消掉了，还顺手吞掉按键
            return;
        }
        ...
        if (screen instanceof ScopeScreen scope) {
            lastHotkeyTick = now;
            scope.closeScope();                              // ← 再按一次 = 收起
```

一旦某次按键穿过守卫把面板打开，**紧接着的下一次**（>250 ms）就是"收起"。连按时最终停在"开"还是"关"取决于落点。

### 5.2 AE 吞键 ⇒ 玩家拿不到任何反馈

`AETextField#keyPressed`（反编译原文意）：

```java
public boolean keyPressed(int keyCode, int scanCode, int modifiers) {
    if (super.keyPressed(keyCode, scanCode, modifiers)) return true;
    return isFocused() && canConsumeInput() && keyCode != GLFW_KEY_ESCAPE && keyCode != GLFW_KEY_TAB;
}
```

聚焦期间 F9 被它吃掉，AE 界面毫无反应；本模组被守卫拦下时**不 cancel** 事件，于是也没有任何别的效果、没有日志、没有提示。玩家只能理解为"这一下没按上"。

> 界面开着时 `KeyboardHandler` 走 screen 分支，`Screen#passEvents == false` ⇒ F9 不会进 `KeyMapping` 的点击队列，`KeyBindings#onClientTick` 的排空逻辑在这里不起作用。**不存在"按够次数就兑现"的机制**，所有延迟都来自上面那两个计时器。

---

## 六、为什么不采用 1.16.5 分支的"F1–F25 豁免"

| 分支 | 现状 | 处置 |
|---|---|---|
| `1.16.5-forge` | `blocksHotkey(screen, keyCode)` = `!isFunctionKey(keyCode) && isTypingNow(screen)`，**功能键永不被文本框挡** | 当时的权宜之计：AE2 8.x 终端**一打开就自动聚焦**搜索框，不豁免则面板根本打不开 |
| `1.12.2-forge` | 同上（`isFunctionKey` 直接 `return false`） | 同上 |
| **`main`（1.21.1）** | 直接 `isTypingNow(screen)`，没有 keyCode | 见下 |
| `1.20.1-neo` / `1.18.2-forge` | 同 main | 同 main |

**main 不采用这条豁免**，理由：

1. 它是**一刀切**：把"当前在打字"这个判断彻底关掉，等于放弃了"聚焦时让路"的保护，只换来功能键能用。
2. 代价是"真有模组把 F9 当输入框快捷键时被抢"——属于模组冲突。
3. 本问题的正解不是"不看焦点"，而是"**焦点一变就不拦**"（第 7 节）。这样做完：
   - 聚焦期间 F9 仍被拦（与 1.16.5 相反，但符合"能打字的键必须让路"的一致性）；
   - **失焦当帧立刻可用**（用户诉求）；
   - JEI / REI / EMI 那种"看不见焦点"的浮层搜索框**仍然被保护**（1.16.5 的豁免做不到这一点）。
4. 唯一残留代价：如果某个界面**自动聚焦搜索框且无法手动失焦**，功能键会被一直拦住。缓解项见 7.4（可选的 opt-in 配置）。

---

## 七、修复计划（本会话只出方案，未改代码）

### 7.1 主修：第 3 层从"纯计时"改成"焦点快照 + 短时效"

**核心思想**：`lastCharConsumed` 只能证明"**当时**有东西在吃字符"，不能证明"**现在**还在吃"。所以要在吃字符的那一刻，把"当时谁有焦点"记下来；判定时与"现在谁有焦点"比对，**不一致就说明输入已经结束，立刻放行**。

`TextInputGuard` 增加一个快照（`Object` 引用比较即可，`Screen#getFocused()` 返回的就是控件对象）：

```java
/** 上一次吃字符时，谁拿着焦点（null = 谁都没有，例如 JEI/REI 那种自管输入的框） */
@Nullable private static Object lastCharFocusOwner;
/** 上一次吃字符发生在哪个界面（换界面了就不用再拦） */
@Nullable private static Object lastCharScreen;

public static void onCharTypedPre(ScreenEvent.CharacterTyped.Pre event) {
    lastCharConsumed = true;
    lastCharTick = LogiScopeMod.probes().currentTick();
    lastCharScreen = event.getScreen();
    lastCharFocusOwner = event.getScreen().getFocused();   // ← 新增：快照
}

/** 第 3 层：只有在"焦点与吃过字符时一致"的前提下才拦 */
private static boolean lastCharWasConsumed(@Nullable Screen screen) {
    if (!lastCharConsumed || screen != lastCharScreen) {
        return false;                                      // 换界面了 / 本来就没吃 → 不拦
    }
    if (screen.getFocused() != lastCharFocusOwner) {
        return false;                                      // ★ 焦点变了（失焦 / 转到别的控件）→ 立刻放行
    }
    return LogiScopeMod.probes().currentTick() - lastCharTick <= CONSUMED_CHAR_TTL;
}

public static boolean isTypingNow(@Nullable Screen screen) {
    return hasVanillaTextFocus(screen) || JeiSearchProbe.hasKeyboardFocus() || lastCharWasConsumed(screen);
}
```

**为什么这正好解决 AE 的问题**（逐场景对照）：

| 场景 | 吃字符时 `getFocused()` | 按热键时 `getFocused()` | 层 3 | 结果 |
|---|---|---|---|---|
| AE 搜索框里打字 → 直接按 F9 | `searchField` | `searchField` | 一致 ⇒ 拦 | 层 1 也拦（合理，保留） |
| **AE 搜索框里打字 → 按 Enter（失焦）→ 按 F9** | `searchField` | **`null`** | 不一致 ⇒ **放行** | **面板立刻弹出（本次诉求）** |
| AE 打字 → 点另一个控件（焦点转走）→ F9 | `searchField` | 另一个控件 | 不一致 ⇒ 放行 | 立刻弹出 |
| JEI 搜索框里打字（JEI 框不在 children 里） | AE 的 `searchField` 或 `null` | 同左（未变） | 一致 ⇒ 拦 | 层 2 也拦；字母热键安全 |
| REI/EMI 浮层搜索框里打字（无第 2 层探针） | `null` | `null` | 一致 ⇒ 拦（靠 TTL） | **保护不变** |
| 关闭终端后在世界上打字（无界面） | — | `screen == null` | 提前 `false` | 不拦 |

> 关键点：**"看不见焦点的浮层搜索框"在打字期间焦点是恒定的（通常一直是 `null`）**，快照判据对它们完全等价于原来的行为，保护力度一点没丢；而"焦点可见的搜索框"一旦失焦，快照必然变化 ⇒ 死亡窗口消失。

### 7.2 兜底：`CONSUMED_CHAR_TTL` 60 → 10 tick

快照只能捕捉"焦点变了"的情况。还有一种残留：**焦点没变但玩家已经不想打字了**（AE 里点物品格不会让搜索框失焦——`Screen#mouseClicked` 只在"某个 child 吃掉点击"时才 `setFocused`，而 AE 的仓库网格是自绘的、不走 children）。这类情况只能靠时间兜底。

- 60 tick（3 s）→ **10 tick（0.5 s）**。
- 对层 3 的目标场景（JEI/REI/EMI）**没有实质削弱**：连续打字的键间隔远小于 0.5 秒，窗口一直被刷新；一旦停手，0.5 秒后快捷键即可用。
- 副作用：在"焦点不可见的框"里打字、停顿 >0.5 s 后再敲一个字母键，理论上可能触发快捷键。这是**可接受的取舍**（0.5 秒的停顿已算"打完一段"，且这些模组的搜索框本身通常有独立探针或第 2 层兜底）。

### 7.3 可选加固（按需，不做也不影响主诉）

| 项 | 做法 | 收益 / 风险 |
|---|---|---|
| 层 3 作用域限定 | 仅当"当前界面里没有任何可识别的文本框"时才让层 3 生效 | 连"点物品格不失焦"也能立刻用；**风险**：REI/EMI 叠在带文本框的容器界面上会漏判（JEI 有第 2 层兜底，安全） |
| 鼠标点击后清除 | 监听 `ScreenEvent.MouseButtonPressed.Post`，若点击后仍无任何可见文本框焦点则清 `lastCharConsumed` | 直觉友好；**风险**：在 REI/EMI 里"先点框再打字"时，点完的第一下字母键可能泄漏给热键。**不建议默认开** |
| 拦截可见反馈 | 被守卫拦时置一个 `pendingFlashKey`，面板下次打开时闪一句；或 `LOGGER.debug` 打一行 | 让"按了没反应"可诊断，不改变行为 |

### 7.4 明确不做的两件事

1. **不引入 F1–F25 豁免**（见第六节）。
2. **不把开关语义挪到守卫之前**：面板开着时仍要先过守卫，否则在面板自己的输入框里打字会被 F9 意外关掉面板。

如果将来确实遇到"界面自动聚焦搜索框且无法手动失焦"的个别模组，再单独加一个**默认关闭**的客户端配置项（`functionKeysIgnoreTextFieldFocus`），由用户自己承担冲突风险——不要作为默认行为。

### 7.5 一致性：让面板自己的筛选框也走"可见焦点"这条道

`ScopeScreen` 的输入框是自绘的，不在 `children()` 里，层 1 看不见它，只能靠层 3 兜（3 秒锁）。建议：

```java
// ScopeScreen 内新增
public boolean hasTextFocus() {
    return renameFocus || archFilterFocus || pickerFilterFocus || (page == Page.DATA && dataFocus != 0);
}
```

`TextInputGuard` 里把它当作与层 1 同级的"可见焦点"：

```java
private static boolean hasVisibleTextFocus(@Nullable Screen screen) {
    if (hasVanillaTextFocus(screen)) return true;
    return screen instanceof ScopeScreen scope && scope.hasTextFocus();   // 需要 import 本模组的界面类
}
```

这样：面板筛选框聚焦时 F9 仍不抢键（`../VERIFY.md` G6 的设计不变）；**按 Enter/Esc 收起焦点后，面板里的"自绘输入框"也不再出现在快照里 ⇒ 立刻可用**（配合 7.1 的快照判据，写 `lastCharFocusOwner` 时把 `ScopeScreen#hasTextFocus()` 当作一个哨兵对象放进快照）。
若不想让守卫依赖 `ui.ScopeScreen`（包依赖方向），可改成在 `ScopeScreen` 里注册一个静态的 `BooleanSupplier` 到 `TextInputGuard`，避免 bind → ui 的反向依赖。

> **改动面清单（要动几条线、几个文件）见第十二节。**

---

## 八、行为矩阵（修复前 / 修复后）

| # | 操作 | 修复前 | 修复后 |
|---|---|---|---|
| 1 | AE 搜索框聚焦，打字过程中按 F9 | 无反应 | **无反应（不变，设计如此）** |
| 2 | AE 打字 → 按 Enter 失焦 → 立刻按 F9 | 最长 3 秒无反应 | **当帧弹出** |
| 3 | AE 打字 → 点另一个控件 → 按 F9 | 最长 3 秒无反应 | **当帧弹出** |
| 4 | AE 打字 → 点物品格（不失焦）→ 按 F9 | 无反应（层 1） | 无反应（层 1）；停了 0.5 秒后仍被层 1 拦，需 Enter |
| 5 | 关掉终端（在世界上）按 F9 | 正常 | 正常 |
| 6 | JEI 搜索框里打字时按字母键（把热键临时改成 `]`） | 不抢键 | **不抢键（不变）** |
| 7 | 面板筛选框里打字 → 按 F9 收面板 | 无反应 | 无反应；**Enter 收起焦点后立刻可收** |

---

## 九、验证清单（改完后按此复测）

| # | 场景 | 期望 |
|---|---|---|
| 1 | AE 终端 → 点搜索框 → 输入 `iron` → 按 **Enter** → 立刻按 F9 | 面板**当帧**弹出，不再有 3 秒等待 |
| 2 | 同 1，输入后直接按 F9（不失焦） | 仍不弹（回归：聚焦时让路） |
| 3 | 输入后点 AE 的排序按钮（焦点转走）→ 按 F9 | 立刻弹出 |
| 4 | 把热键临时改成 `]` → AE 搜索框里打 `i`、`]` 之外的词 | 不误弹面板（回归 G6 精神） |
| 5 | JEI 搜索框里打字（热键仍是 `]`） | 不误弹面板（层 2 保持） |
| 6 | 面板开着 → 选格页筛选框输入 `#1` → Enter → 按 F9 | 面板立刻收起 |
| 7 | 原版箱子 / 创造背包 / MEK 机器界面按 F9 | 一切照旧 |
| 8 | 连续打字后停顿 0.3 s 再按 F9（AE 已 Enter 失焦） | 立刻可用（TTL 已降到 10 tick） |

**修前先做的证伪实验**（不改代码也行，用日志版临时构建）：在 `onScreenKeyPressed` 守卫 `return` 之前打一行
`LOGGER.debug("guard hit: screen={} focused={} consumed={} dt={}", ...)`。
预期在 AE 里复现出：`focused = appeng.client.gui.widgets.AETextField`（打字中）、
`focused = null` + `consumed = true` + `dt < 60`（Enter 之后按 F9，被层 3 拦住）。
如果 `focused` 在 Enter 之后仍是 `searchField`，说明 AE 版本行为不同，需要按日志调整 7.1 的快照键。

---

## 十、遗留不确定点（诚实标注）

1. 层 1 / 层 3 的命中链条已由**代码 + AE2 19.2.17 字节码 + NeoForge 补丁**逐环核实；"玩家到底用 Enter 还是点别处失焦"属于对症状的重建，没有实机日志（第 9 节给了证伪办法）。
2. AE 里"点物品格不会失焦"这一点由 `Screen#mouseClicked` 的语义推出（自绘网格不走 children）；若实机发现点击后会失焦，则 7.2 的 TTL 甚至可以不降。
3. 第五节"AE 吞键"只解释"为什么没有反馈"，不解释"为什么不弹"，属于放大因素而非必要条件。

---

## 十一、证据与复现命令

```bat
:: AE2 版本与实例
dir "C:\Users\JesseTech\Desktop\JesseTech\exe\waterdrop\.minecraft\versions\1.21.1-NeoForge\mods\appliedenergistics2-*.jar"
:: 自动聚焦开关（本实例为 false）
findstr /i "autoFocusSearch" "...\versions\1.21.1-NeoForge\config\ae2-client.toml"

:: 反编译 AE2 关键类
javap -p -c -classpath <解压目录> appeng.client.gui.widgets.AETextField
javap -p -c -classpath <解压目录> appeng.client.gui.me.common.MEStorageScreen
javap -p -c -classpath <解压目录> appeng.client.gui.WidgetContainer
javap -p -c -classpath <解压目录> appeng.client.gui.AEBaseScreen

:: 对照分支差异（为什么本次不照抄 1.16.5）
git show 1.16.5-forge:src/main/java/com/jessetech/logiscope/bind/TextInputGuard.java
git grep -n "blocksHotkey" 1.16.5-forge -- src/main/java
```

关键字节码证据（节选）：

```
AETextField.keyPressed(int,int,int):
   4: invokespecial EditBox.keyPressed:(III)Z
   7: ifeq 12
  19: invokevirtual canConsumeInput:()Z
  33: iload_1 ; sipush 256 (ESC) ; if_icmpeq 44
  36: sipush 258 (TAB) ; if_icmpeq 44
  40: iconst_1 ; goto 45           // 其余所有键 → return true（吞掉）

MEStorageScreen.keyPressed(int,int,int):
   4: invokevirtual AETextField.isFocused:()Z
  11: sipush 257 (ENTER) ; if_icmpne 32
  22: invokevirtual AETextField.setFocused:(Z)V     // ← 失焦（层 3 的快照判据要抓的就是这一下）
  27: invokevirtual setFocused:(GuiEventListener)  // ← Screen.focused = null
  30: iconst_1 ; ireturn

MEStorageScreen.init():
 169: invokevirtual shouldAutoFocus:()Z
 180: invokevirtual setInitialFocus:(GuiEventListener)   // AEConfig.isAutoFocusSearch()

AEBaseScreen.init():
  12: invokedynamic ... (AEBaseScreen) -> Consumer      // lambda$init$1 = addRenderableWidget
  24: invokevirtual WidgetContainer.populateScreen(...) // 搜索框因此进入 Screen.children()
```

跨参文档：`../ARCHITECTURE.md`（三层守卫一节）、`docs/PROGRESS.md:469`（"刚打完字要多按一次"）、
`docs/RELEASE-0.1.3.md:42`（1.16.5 分支的功能键豁免及当时的理由）、`docs/VERIFY.md:204`（G6）。

---

## 十二、改动面：需要动几条线、几个文件

逐分支核对了 `bind/TextInputGuard.java` 的实际内容（`git grep` 行号）：

| 线 | 守卫现状 | 是否踩坑 | 处置 |
|---|---|---|---|
| **`main`（1.21.1）** | 三层 + `CONSUMED_CHAR_TTL = 60`，`isTypingNow(screen)` 无 keyCode | ✅ 直接踩 | **必须改** |
| **`1.20.1-neo`** | 与 main **逐字一致**（TTL/字段/方法行号完全相同：60/66/79/85/93/94/138/139/142） | ✅ 同样踩 | **必须改**，补丁可整段照搬（仅 import 是 `net.minecraftforge.client.event.ScreenEvent`，类 API 相同） |
| **`1.18.2-forge`** | 同上，与 main 逐字一致 | ✅ 同样踩 | **必须改**，同上 |
| `1.16.5-forge` | 三层 + TTL 60，**但多了一条 `blocksHotkey`（`!isFunctionKey` ⇒ F1–F25 完全豁免）** | ⚠️ **默认 F9 下看不见**（功能键根本走不到守卫）；只有玩家把热键改回 `]`/`i` 才会撞上 3 秒死区 | **可选（低优先）**：只把 `lastCharWasConsumed` 换成快照版 + 降 TTL；**保留** `blocksHotkey`（AE2 8.x 终端会自动聚焦搜索框，这条豁免仍然必需） |
| `1.12.2-forge` | **没有第 3 层**。规则是"功能键永不让路；非功能键 + 有界面 ⇒ 一律让路" | ❌ 无 3 秒死区 | **不改**（它的取舍与本次诉求无关） |

### 12.1 每条"必改线"的文件与规模

| 文件 | 改动 | 行数 |
|---|---|---|
| `bind/TextInputGuard.java` | 加 2 个快照字段；`onCharTypedPre` 记快照；`lastCharWasConsumed(screen)` 加两条早退；`CONSUMED_CHAR_TTL` 60 → 10 | ~15 行，**签名不变** |
| `bind/KeyBindings.java` | **不改**（`isTypingNow(screen)` 签名保持原样，本修法不依赖 keyCode） | 0 行 |
| 构建 / 发布 | 各线各自升版本号、各自 `build`（按仓库惯例会自动部署到对应实例并删旧 jar） | — |

也就是说：**核心修复 = 每条线只动 1 个文件、约 15 行**。

### 12.2 可选项各自的改动面

| 可选项 | 涉及文件 | 建议 |
|---|---|---|
| 7.5 面板自绘输入框一致性 | `ui/ScopeScreen.java`（+`hasTextFocus()`）+ `TextInputGuard`（1 行分支）| ✅ 建议做。**5 条线都有这套自绘输入框**（`renameFocus` / `archFilterFocus` / `pickerFilterFocus` 在 5 个分支都存在），所以真做就是 5 条线 × 1 文件 |
| 7.3 层 3 作用域限定 | 仅 `TextInputGuard` | ⏸ 暂缓：省下的只是"点物品格不失焦"这一种情况，却引入 REI/EMI 漏判风险 |
| 5.1 去抖改为"只忽略不 cancel" | `bind/KeyBindings.java`（1 行） | ⏸ 顺手项，可与其他改动一起做；不做也不影响主诉 |
| 7.4 opt-in 配置（自动聚焦界面用） | `LogiScopeConfig` + `TextInputGuard`（1 行） | ⏸ 等真有人反馈再做，别提前引入默认行为变更 |

### 12.3 落地顺序建议

1. **`main` 先做**（唯一有实机复现环境的线），按第九节清单复测 1/2/4/5/6/7 六条。
2. 通过后，`1.20.1-neo` / `1.18.2-forge` 直接照搬同一段 diff——这三条线的 `TextInputGuard` 除 import 外逐字相同，`git cherry-pick` 或手工复制都不会有真冲突；只需各跑一次编译 + 各自实例的冒烟（AE2 版本不同，但走的是同一套 `EditBox` 焦点契约）。
3. `1.16.5-forge` 视需要再补（做的话**不要删** `blocksHotkey`，只在它内部把第 3 层换成快照版）。
4. `1.12.2-forge` 保持现状。

**结论：3 条线必须改（main / 1.20.1-neo / 1.18.2-forge，各 1 文件 ≈ 15 行）；1 条线可选（1.16.5，默认键位下用户感知不到）；1 条线不动（1.12.2）。**

---

## 十三、实施记录（7.1 + 7.2 已落地）

| 线 | 提交 | 改动文件 | 平台 API 差异 | 编译验证 |
|---|---|---|---|---|
| `main`（1.21.1） | `8a6c42a` | `bind/TextInputGuard.java` | `ScreenEvent.CharacterTyped.Pre/Post`、`Screen#getFocused()` | `gradlew compileJava --offline` ✅ |
| `1.20.1-neo` | `9d7a005` | 同上 | `net.minecraftforge.client.event.ScreenEvent.CharacterTyped`、`Screen#getFocused()` | ✅ |
| `1.18.2-forge` | `275cc89` | 同上 | `ScreenEvent.KeyboardCharTypedEvent`、`Screen#getFocused()` | ✅（仅有既存 deprecation 警告） |
| `1.16.5-forge` | `d536c76` | 同上 | `GuiScreenEvent.KeyboardCharTypedEvent`、`Screen#getListener()`（`IGuiEventListener`）；**保留 `blocksHotkey` 的功能键豁免** | ✅（仅有既存 deprecation 警告） |
| `1.12.2-forge` | —（未改） | — | 无第 3 层、无 TTL；规则是"功能键永不让路；非功能键 + 有界面 ⇒ 一律让路"，不存在失焦后的死区 | — |

改动内容（四条线一致）：

1. `CONSUMED_CHAR_TTL` `60 → 10`（3 秒 → 0.5 秒）。
2. 新增两个快照字段 `lastCharScreen` / `lastCharFocusOwner`，在 `onCharTypedPre` 里记录当前界面与焦点对象。
3. `lastCharWasConsumed()` 改签名为 `lastCharWasConsumed(Screen screen)`：**界面变了、或 `getFocused()`/`getListener()` 与快照不一致 ⇒ 立即返回 false（放行）**；其余逻辑不变。
4. `isTypingNow` 只把 `screen` 传下去，对外签名不变 —— **`KeyBindings` 一行未动**。
5. 同步更新类注释（把"只靠 TTL 自愈"的旧描述换成"焦点快照 + 短 TTL"的取舍说明）。

未做（按第七节列为可选/暂缓，本次不动）：7.3 层 3 作用域限定、7.4 opt-in 配置、7.5 面板自绘输入框一致性、5.1 去抖改"只忽略不 cancel"。实机复测仍按第九节清单执行（第 1、2、6 条是本修复的直接验收项）。
