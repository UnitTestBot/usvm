'use strict'

function hasFields(record, fields) {
  return record !== null && typeof record === 'object' && !Array.isArray(record) &&
    Object.keys(record).length === fields.length && fields.every(field => Object.hasOwn(record, field))
}

function isDenseArray(values, length) {
  if (!Array.isArray(values) || values.length !== length) return false

  // Array.every skips holes. Missing elements cannot represent generated values.
  for (let i = 0; i < length; i++) {
    if (!Object.hasOwn(values, i)) return false
  }
  return true
}

function inDomains(tuple, domains) {
  if (!isDenseArray(tuple, domains.length)) return false

  // fast-check integer excludes -0, which would also silently turn into 0 in JSON.
  return domains.every(([min, max], i) => {
    const value = tuple[i]
    return Number.isSafeInteger(value) && !Object.is(value, -0) && min <= value && value <= max
  })
}

function validateInput(subject, input) {
  if (!hasFields(input, ['setup', 'query'])) throw new RangeError('Expected setup and query')
  if (!inDomains(input.query, subject.domains)) throw new RangeError('Query outside the input domain')

  subject.validateSetup(input.setup)
}

module.exports = { validateInput, hasFields, isDenseArray, inDomains }
