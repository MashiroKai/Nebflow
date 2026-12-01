// dirRefreshGate.js — 目录刷新突发合并闸（file-list-incremental 批 2026-12-01）。
//
// 纯调度逻辑、零 DOM / 零网络依赖：explorer.js 用它把全树刷新的突发调用源
// （焦点回来 / 慢对账 tick / 重连补偿 / watch OVERFLOW）在去抖窗内合并为一次；
// node 夹具（evidence/debounce_burst_spec.mjs）直接 import 本模块断言
// 「突发 N 次 → 1 次」语义（规格测试 ④）。用户操作腿（操作回执 refreshDirOf）
// 走 runNow 直跑、零去抖——操作反馈的即时感不进合并层。

/** 去抖窗（毫秒）：覆盖焦点 250ms 定时器与 60–120s 对账 tick 同帧相撞的窗口，
 *  又不至于让重连补偿、OVERFLOW 兜底刷新可感知变慢（<0.5s）。 */
export const DEFAULT_DEBOUNCE_MS = 400;

/**
 * 建一只按 key 合并的刷新闸。
 *   - schedule(key, run)：窗内同 key N 次 → 窗尾恰好 1 次 run（去抖语义）；
 *   - runNow(key, run)：清掉该 key 在窗内的挂起轮（若有）后**立即**执行 run——
 *     用户操作腿专用（操作回执的即时重列不被去抖吞延迟）；
 *   - clear()：全量清场（reroot / 会话切换）。
 * schedule/cancel 参数是 setTimeout/clearTimeout 的注入点（夹具用受控时钟）；
 * 生产缺省即全局定时器。
 */
export function createRefreshGate(debounceMs = DEFAULT_DEBOUNCE_MS, schedule = setTimeout, cancel = clearTimeout) {
  const timers = new Map(); // key → 挂起轮 timer
  const pending = new Map(); // key → 窗内出现过调度（true）
  return {
    /** 调度一次 key 刷新；返回 true = 本调用新挂了窗（首次），false = 已在窗内被吞并。 */
    schedule(key, run) {
      pending.set(key, true);
      if (timers.has(key)) return false;
      timers.set(
        key,
        schedule(() => {
          timers.delete(key);
          const had = pending.get(key) === true;
          pending.delete(key);
          if (had) run();
        }, debounceMs)
      );
      return true;
    },
    /** 立即执行：先清该 key 在窗内的挂起轮（避免窗尾再跑一次重复刷新），后直跑。 */
    runNow(key, run) {
      const t = timers.get(key);
      if (t !== undefined) {
        cancel(t);
        timers.delete(key);
      }
      pending.delete(key);
      run();
    },
    /** 全量清场。 */
    clear() {
      for (const t of timers.values()) cancel(t);
      timers.clear();
      pending.clear();
    },
  };
}
