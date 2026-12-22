kotandem:
  application:
    environment: development
  server:
    host: 127.0.0.1
    port: 8080
    maxRequestBytes: 65536
  auth:
    token: ${KOTANDEM_TOKEN}
