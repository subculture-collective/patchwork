export interface RetentionSchedulerOptions {
    name?: string;
    keepAlive?: boolean;
    enforce(): Promise<void>;
    intervalMs: number;
    onError(error: unknown): void;
}

export interface RetentionScheduler {
    trigger(): void;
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
    const trigger = () => {
        if (!running) pending = run();
    };
    const interval = setInterval(trigger, options.intervalMs);
    if (!options.keepAlive) interval.unref();

    return {
        trigger,
        stop: () => {
            stopped = true;
            clearInterval(interval);
            return pending;
        },
    };
};
