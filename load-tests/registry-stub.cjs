const http = require('node:http');

const manifest = {
  'manifest-version': 'load-test',
  'plugin-id': 'lifecycle-plugin',
  'plugin-version': '1.0.0',
  name: 'Lifecycle load test plugin',
  frontend: { 'url-web': 'https://example.com' },
  backend: {
    'health-url': 'http://plugin-stub:8080/lifecycle-health',
    'control-url': 'http://plugin-stub:8080/control',
  },
};

http.createServer((request, response) => {
  if (request.method === 'GET' && request.url === '/v1/plugins/lifecycle-plugin/versions/1.0.0/manifest') {
    response.writeHead(200, { 'Content-Type': 'application/json' }).end(JSON.stringify(manifest));
    return;
  }
  response.writeHead(404).end();
}).listen(8080, '0.0.0.0');
