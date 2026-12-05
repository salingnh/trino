'use strict';

const assert = require('node:assert/strict');
const {test} = require('node:test');
const checkCla = require('./check-cla.js');

function fixture({fork = false, signed = true, eventName = 'pull_request'} = {}) {
    const writes = [];
    const reads = [];
    const errors = [];
    const pullRequest = {
        number: 123,
        base: {sha: 'base', repo: {full_name: 'trinodb/trino'}},
        head: {sha: 'head', repo: {full_name: fork ? 'contributor/trino' : 'trinodb/trino'}},
    };
    const recordWrite = name => async args => {
        writes.push({name, args});
    };
    const github = {
        rest: {
            repos: {
                getContent: async () => {
                    reads.push('contributors');
                    return {data: {
                        encoding: 'base64',
                        content: Buffer.from(JSON.stringify(signed ? ['alice'] : [])).toString('base64'),
                    }};
                },
                compareCommitsWithBasehead: async args => {
                    reads.push(args.basehead);
                    return {data: {
                        total_commits: 1,
                        commits: [{sha: 'commit', author: {login: 'alice'}, commit: {author: {email: 'alice@example.com'}}}],
                    }};
                },
            },
            pulls: {get: async () => ({data: pullRequest})},
            issues: Object.fromEntries(['addLabels', 'removeLabel', 'createComment', 'updateComment', 'deleteComment', 'listComments']
                .map(name => [name, recordWrite(name)])),
        },
        paginate: async () => [],
    };
    const context = {
        repo: {owner: 'trinodb', repo: 'trino'},
        eventName,
        payload: {pull_request: pullRequest},
    };
    return {
        context,
        writes,
        reads,
        errors,
        run: async () => {
            const previousExitCode = process.exitCode;
            process.exitCode = undefined;
            try {
                await checkCla({github, context, core: {error: message => errors.push(message)}});
                return process.exitCode;
            }
            finally {
                process.exitCode = previousExitCode;
            }
        },
    };
}

test('same-repository signed PR receives the CLA label', async () => {
    const check = fixture();
    assert.equal(await check.run(), undefined);
    assert.deepEqual(check.writes.map(write => write.name), ['addLabels']);
    assert.deepEqual(check.writes[0].args.labels, ['cla-signed']);
    assert.deepEqual(check.reads.sort(), ['base...head', 'contributors']);
});

test('same-repository unsigned PR fails and receives a comment', async () => {
    const check = fixture({signed: false});
    assert.equal(await check.run(), 1);
    assert.deepEqual(check.writes.map(write => write.name), ['removeLabel', 'createComment']);
    assert.match(check.errors[0], /CLA is missing for contributors: alice/);
});

for (const signed of [true, false]) {
    test(`fork PR is checked without writes when signed=${signed}`, async () => {
        const check = fixture({fork: true, signed});
        assert.equal(await check.run(), signed ? undefined : 1);
        assert.deepEqual(check.writes, []);
        assert.deepEqual(check.reads.sort(), ['base...head', 'contributors']);
        assert.equal(check.errors.length, signed ? 0 : 1);
    });
}

test('PR from a deleted fork remains read-only', async () => {
    const check = fixture();
    check.context.payload.pull_request.head.repo = null;
    assert.equal(await check.run(), undefined);
    assert.deepEqual(check.writes, []);
    assert.equal(check.reads.length, 2);
});

test('trusted comment can update a fork PR', async () => {
    const check = fixture({fork: true, eventName: 'issue_comment'});
    check.context.payload = {
        issue: {number: 123, pull_request: {}},
        comment: {body: '/cla-check', author_association: 'MEMBER'},
    };
    assert.equal(await check.run(), undefined);
    assert.deepEqual(check.writes.map(write => write.name), ['addLabels']);
});

test('untrusted comment does not read or update CLA data', async () => {
    const check = fixture({eventName: 'issue_comment'});
    check.context.payload = {
        issue: {number: 123, pull_request: {}},
        comment: {body: '/cla-check', author_association: 'CONTRIBUTOR'},
    };
    assert.equal(await check.run(), undefined);
    assert.deepEqual(check.writes, []);
    assert.deepEqual(check.reads, []);
});

test('merge group retains a failing read-only CLA verdict', async () => {
    const check = fixture({signed: false, eventName: 'merge_group'});
    check.context.payload = {merge_group: {base_sha: 'group-base', head_sha: 'group-head'}};
    assert.equal(await check.run(), 1);
    assert.deepEqual(check.writes, []);
    assert.deepEqual(check.reads.sort(), ['contributors', 'group-base...group-head']);
});

test('legacy target event remains compatible with trusted automation', async () => {
    const check = fixture({fork: true, eventName: 'pull_request_target'});
    assert.equal(await check.run(), undefined);
    assert.deepEqual(check.writes.map(write => write.name), ['addLabels']);
});
