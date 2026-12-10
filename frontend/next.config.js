const path = require("node:path");

const nextConfig = {
  turbopack: {
    root: path.join(__dirname),
  },
  // Next 16 writes an AGENTS.md into the app directory; the repo already has one.
  agentRules: false,
  devIndicators: false,
};

module.exports = nextConfig;
