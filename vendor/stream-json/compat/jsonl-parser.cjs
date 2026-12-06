'use strict';

// MinIO 8.0.7's NotificationPoller loads stream-json 1.x's JsonlParser and calls make().
// The 3.x parser emits the same {key, value} items as a Node Duplex.
const { default: parser } = require('../src/jsonl/parser.js');

module.exports = { make: options => parser.asStream(options) };
