import { AsyncLocalStorage } from 'node:async_hooks';
import { Pool, type PoolClient } from 'pg';

const localCommand = new AsyncLocalStorage<boolean>();

export function runLocalCommand<T>(effect: () => Promise<T>): Promise<T> {
    return localCommand.run(true, effect);
}

type Checkout = Parameters<Pool['connect']>[0];

/** Pool.query also uses connect. Fail before queuing behind our own transaction. */
export class CommandPool extends Pool {
    override connect(): Promise<PoolClient>;
    override connect(callback: Checkout): void;
    override connect(callback?: Checkout): Promise<PoolClient> | void {
        if (localCommand.getStore()) {
            const error = new Error('Local commands must use the executor client');
            if (callback) return callback(error, undefined, () => {});
            return Promise.reject(error);
        }
        return callback ? super.connect(callback) : super.connect();
    }
}
