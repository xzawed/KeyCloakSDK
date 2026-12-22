/**
 * `abortedOr` — which error a failed auth call throws when a caller signal is present. The caller's `reason` only when the
 * failure **is** that abort (the reason is the error or in its cause chain — openid-client wraps a fetch rejection in
 * `ClientError({ cause })`); any other failure keeps the lane's SDK error even if the signal aborted afterwards.
 *
 * The windows this pins cannot be hit deterministically through the network (Grok leg, this PR): the SDK's own deadline
 * rejects the fetch and the caller aborts before the `catch`; or a 400 `invalid_grant` is buffered and the caller aborts
 * before oauth4webapi throws. Both used to come back as the caller's reason.
 */
import { describe, expect, it } from 'vitest'
import { abortedOr, withCallerSignal } from '../../src/call-signal.js'

const WRAPPED = new Error('sdk error')
const wrap = (): unknown => WRAPPED

function aborted(reason?: unknown): AbortSignal {
  const c = new AbortController()
  c.abort(reason)
  return c.signal
}

describe('abortedOr', () => {
  it('without a signal, or with one not aborted, is the SDK error', () => {
    expect(abortedOr(undefined, new Error('x'), wrap)).toBe(WRAPPED)
    expect(abortedOr(new AbortController().signal, new Error('x'), wrap)).toBe(WRAPPED)
  })

  it('the failure that is the reason itself is the reason', () => {
    const reason = new Error('stop')
    expect(abortedOr(aborted(reason), reason, wrap)).toBe(reason)
  })

  it('a reason inside the cause chain (openid-client ClientError) is the reason', () => {
    const reason = new Error('stop')
    const e = new Error('something went wrong', { cause: new Error('mid', { cause: reason }) })
    expect(abortedOr(aborted(reason), e, wrap)).toBe(reason)
  })

  it('a primitive reason is matched too', () => {
    expect(abortedOr(aborted('stop'), 'stop', wrap)).toBe('stop')
  })

  it('the SDK deadline that fired first stays the SDK error though the caller aborted after', () => {
    const timeout = new DOMException('The operation was aborted due to timeout', 'TimeoutError')
    expect(abortedOr(aborted(new Error('late')), timeout, wrap)).toBe(WRAPPED)
  })

  it('a server error that arrived stays the SDK error though the caller aborted after', () => {
    const e = new Error('invalid_grant', { cause: { error: 'invalid_grant' } })
    expect(abortedOr(aborted(), e, wrap)).toBe(WRAPPED)
  })

  it('a cyclic cause chain ends', () => {
    const e = new Error('loop') as Error & { cause?: unknown }
    e.cause = e
    expect(abortedOr(aborted(), e, wrap)).toBe(WRAPPED)
  })
})

describe('withCallerSignal', () => {
  it('an already aborted signal throws its reason before fn runs', async () => {
    const reason = new Error('stop')
    let ran = false
    await expect(
      withCallerSignal(aborted(reason), async () => {
        ran = true
      }),
    ).rejects.toBe(reason)
    expect(ran).toBe(false)
  })
})
