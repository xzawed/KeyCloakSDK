/**
 * Repeated member name — the scanner itself (`namesMemberTwice` in `src/token-response-cap.ts`). It judges a JSON text:
 * some object, at any depth, names a member more than once, names compared after unescaping. Text that is not JSON at
 * all is not this family (false). The lanes' behaviour is `repeated-member-name.test.ts`.
 */
import { describe, expect, it } from 'vitest'
import { namesMemberTwice } from '../../src/token-response-cap.js'

const U = '\\u'

describe('repeated member name — namesMemberTwice', () => {
  const cases: Array<[string, boolean]> = [
    ['{"a":1,"a":2}', true],
    ['{"a":1,"b":2,"a":3}', true],
    [' { "a" : 1 , "a" : 2 } ', true],
    ['{"o":{"a":1,"a":2}}', true],
    ['[{"a":1,"a":2}]', true],
    ['{"q":[1,{"a":1},{"b":[{"c":1,"c":2}]}]}', true],
    [`{"a":1,"${U}0061":2}`, true],
    [`{"${U}0061ctive":true,"active":false}`, true],
    [`{"a\\"b":1,"a${U}0022b":2}`, true], // an escaped quote, two spellings
    [`{"${U}d83d${U}de00":1,"\u{1F600}":2}`, true], // a surrogate pair and the character it spells
    ['{"":1,"":2}', true],
    ['{"a":{},"a":[]}', true],
    // controls
    ['{"a":1,"b":2}', false],
    ['{"a":{"a":1}}', false],
    ['{"p":{"a":1},"q":[{"a":2},{"a":3}]}', false],
    ['{"a":1,"A":2}', false],
    ['{"x":"a","y":"a"}', false],
    ['{"x":"{\\"a\\":1,\\"a\\":2}"}', false],
    ['{"a\\\\":1,"a":2}', false], // an escaped backslash ends the name — `a\` is not `a`
    ['["a","a"]', false],
    ['{}', false],
    ['[]', false],
    ['"a"', false],
    ['5', false],
    // not JSON at all — not this family
    ['{"a":1,"a":2', false],
    ['{"a":1,"a":2}x', false],
    ['not json', false],
    ['', false],
  ]
  it.each(cases)('%s → %s', (text, expected) => {
    expect(namesMemberTwice(text)).toBe(expected)
  })
})
