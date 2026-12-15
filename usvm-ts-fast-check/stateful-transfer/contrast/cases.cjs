'use strict'

const { read } = require('./fetch.cjs')
const domains = {
  control: [[1, 3600000], [1, 3600000], [1, 3600000]],
  events: [[1, 107892], [1, 172800000], [1, 3600000]],
  shifts: [[0, 86400000], [60000, 3600000], [0, 86400000], [60000, 3600000], [0, 86400000]],
  clips: [[0, 86400], [1, 2880], [0, 90000], [1, 3000], [0, 108000]],
}

function spec(name) {
  const full = read(name + '.ts')
  return { domains: domains[name], files: [], validateSetup: () => {}, full: () => full }
}

module.exports = { domains, spec }
