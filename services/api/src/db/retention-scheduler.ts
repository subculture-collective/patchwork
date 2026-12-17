export interface RetentionSchedulerOptions {
    enforce(): Promise<void>;
    intervalMs: number;
    onError(error: unknown): void;
}

export interface RetentionScheduler {
    stop(): Promise<void>;
}

export const startRetentionScheduler = (
    options: RetentionSchedulerOptions,
): RetentionScheduler => {
    let running = false;
    let stopped = false;

    const run = async (): Promise<void> => {
        if (running || stopped) return;
        running = true;
        try {
            await options.enforce();
        } catch (error) {
            options.onError(error);
        } finally {
            running = false;
        }
    };

    let pending = run();
    const interval = setInterval(() => {
        if (!running) pending = run();
    }, options.intervalMs);
    interval.unref();

    return {
        stop: () => {
            stopped = true;
            clearInterval(interval);
            return pending;
        },
    };
};
