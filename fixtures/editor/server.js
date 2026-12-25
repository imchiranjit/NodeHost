const http = require('node:http');
const port = Number(process.env.PORT || 3000);
const host = process.env.HOST || '127.0.0.1';
const server = http.createServer((req,res) => {
  res.setHeader('Content-Type','application/json');
  res.end(JSON.stringify({ok:true, port, pid:process.pid}));
});
server.listen(port,host,()=>console.log('Listening',port));
process.on('SIGTERM',()=>server.close(()=>process.exit(0)));
