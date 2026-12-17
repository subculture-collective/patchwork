import { readFileSync, readdirSync } from 'node:fs';
import ts from 'typescript';
import { describe, expect, it } from 'vitest';

const register = readFileSync(new URL('../../../../docs/architecture/command-ownership.md', import.meta.url), 'utf8');
const writes = new Set<string>();
for (const row of register.split('\n').filter(line => line.startsWith('| /'))) {
    const [paths, owner, effect, order, recovery] = row.slice(1, -1).split('|').map(cell => cell.trim());
    if (!paths || !owner || !order || !recovery || !['Local', 'External'].includes(effect ?? '')) {
        throw new Error(`Incomplete command ownership: ${row}`);
    }
    for (const path of paths.split(' ')) {
        if (writes.has(path)) throw new Error(`Duplicate ownership: ${path}`);
        writes.add(path);
    }
}
const reads = new Set(register.split('## Read-only')[1]?.match(/\/[\w.:/-]+/g));

// One dispatch callback can serve multiple routes. Budget reviewed call sites separately
// so another callback on an already registered path also requires review.
const callbacks: Record<string, number> = {
    'index.ts': 16, // aid 5, directory 3, volunteer 3, moderation 1, lifecycle 4
    'account-onboarding-handler.ts': 1,
    'account-privacy-handler.ts': 1,
    'chat-handler.ts': 1,
    'coordination-handler.ts': 1,
    'coordination-scheduling-handler.ts': 1,
    'durable-safety-handler.ts': 1,
    'group-handler.ts': 1,
    'lifecycle-transition-handler.ts': 1,
    'maintenance-handler.ts': 1,
    'notification-handler.ts': 1, // #380 groups push changes, email disable and confirmation
    'organization-handler.ts': 1,
    'verification-handler.ts': 1,
};

function check(name: string, source: string) {
    let count = 0;
    function visit(node: ts.Node) {
        if (ts.isStringLiteralLike(node) && /^\/[a-z][\w.:/-]*$/.test(node.text)) {
            if (!writes.has(node.text) && !reads.has(node.text)) {
                throw new Error(`Unclassified path in ${name}: ${node.text}`);
            }
        }
        if (ts.isArrayLiteralExpression(node)) {
            const [path, methods] = node.elements;
            if (path && ts.isStringLiteral(path) && methods && ts.isArrayLiteralExpression(methods)
                && methods.elements.some(m => ts.isStringLiteral(m) && m.text !== 'GET')
                && !writes.has(path.text)) {
                throw new Error(`Missing mutation owner: ${path.text}`);
            }
        }
        if (ts.isCallExpression(node)) {
            const fn = ts.isPropertyAccessExpression(node.expression) ? node.expression.name : node.expression;
            if (ts.isIdentifier(fn) && ['executeIdempotent', 'executeIdempotentMutation',
                'executeBodyIdempotentMutation', 'execute', 'executeProvider'].includes(fn.text)) {
                count++;
                if (fn.text === 'executeProvider') {
                    if (name !== 'index.ts') throw new Error('Unexpected provider registration');
                } else if (callbacks[name]) {
                    const direct = fn.text === 'execute';
                    const effect = node.arguments[direct ? 1 : 3];
                    if (!effect || !ts.isArrowFunction(effect)) throw new Error('Expected inline command');
                    const client = effect.parameters[direct ? 0 : 2]?.name;
                    if (!client || !ts.isIdentifier(client)) throw new Error('Missing executor client');
                    let forwarded = false;
                    function inspect(child: ts.Node) {
                        if (ts.isCallExpression(child)) {
                            if (ts.isPropertyAccessExpression(child.expression) && child.expression.name.text === 'connect') {
                                throw new Error('Independent checkout in local command');
                            }
                            const usesClient = child.arguments.some(arg => ts.isIdentifier(arg) && arg.text === clientName);
                            if (usesClient) forwarded = true;
                            if (ts.isPropertyAccessExpression(child.expression)) {
                                const receiver = child.expression.expression;
                                const service = ts.isIdentifier(receiver) ? receiver
                                    : ts.isPropertyAccessExpression(receiver) ? receiver.name : undefined;
                                if (service && /service$/i.test(service.text) && !usesClient) {
                                    throw new Error('Unused executor client in ' + child.expression.name.text);
                                }
                            }
                        }
                        ts.forEachChild(child, inspect);
                    }
                    const clientName = client.text;
                    inspect(effect.body);
                    if (!forwarded) throw new Error('Unused executor client');
                }
            }
        }
        ts.forEachChild(node, visit);
    }
    visit(ts.createSourceFile(name, source, ts.ScriptTarget.Latest));
    if (count > (callbacks[name] ?? 0)) throw new Error(`Review command callbacks in ${name}: found ${count}`);
}

describe('HTTP command ownership', () => {
    it('checks handler registrations including paths omitted from /contracts', () => {
        const dir = new URL('.', import.meta.url);
        const files = readdirSync(dir).filter(file => file.endsWith('-handler.ts'));
        for (const name of ['index.ts', ...files]) {
            const path = new URL(name === 'index.ts' ? '../index.ts' : name, dir);
            check(name, readFileSync(path, 'utf8'));
        }
        expect(Object.keys(callbacks).filter(name => name !== 'index.ts' && !files.includes(name))).toEqual([]);
    });

    it('rejects local registrations that bypass the executor client', () => {
        const register = (effect: string) => check('index.ts', `executeIdempotentMutation(req, did, body, ${effect})`);
        expect(() => register('body => service.write(body)')).toThrow('Missing executor client');
        expect(() => register('(body, key, client) => service.write(body)')).toThrow('Unused executor client');
        expect(() => register('(body, key, client) => body.a ? service.a(client) : service.b()'))
            .toThrow('Unused executor client in b');
        expect(() => register('async (body, key, client) => (await pool.connect()).query("BEGIN")'))
            .toThrow('Independent checkout');
    });

    it('rejects new paths, writes on read routes and unclassified callbacks', () => {
        expect(() => check('new.ts', "route('/new-command')")).toThrow('Unclassified path');
        expect(() => check('new.ts', "['/health', ['GET', 'POST']]")).toThrow('Missing mutation owner');
        expect(() => check('new.ts', "deps.executeIdempotent('/blocks', effect)")).toThrow('Review command callbacks');
    });
});
