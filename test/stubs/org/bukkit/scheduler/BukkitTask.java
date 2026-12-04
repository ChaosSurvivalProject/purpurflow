package org.bukkit.scheduler;

/** 编译用最小桩：对应真实 BukkitTask（可取消的定时任务句柄）。 */
public interface BukkitTask {
    void cancel();
    boolean isCancelled();
}
