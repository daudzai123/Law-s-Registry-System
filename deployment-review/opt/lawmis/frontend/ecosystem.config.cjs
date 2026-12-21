module.exports = {
  apps: [
    {
      name: "lawmis-frontend",
      cwd: "/opt/lawmis/frontend",
      script: "/opt/lawmis/frontend/node_modules/next/dist/bin/next",
      interpreter: "/opt/node22/bin/node",
      node_args: ["--env-file=/etc/lawmis/frontend.env"],
      args: ["start", "--hostname", "127.0.0.1", "--port", "3000"],
      instances: 1,
      exec_mode: "fork",
      watch: false,
      autorestart: true,
      restart_delay: 3000,
      kill_timeout: 10000,
      env: { NODE_ENV: "production" },
    },
  ],
};
