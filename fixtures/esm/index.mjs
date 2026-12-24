import http from 'node:http';
const port = Number(process.env.PORT || 3001);
const server = http.createServer((req,res)=>res.end(JSON.stringify({ok:true,port,pid:process.pid})));
server.listen(port,process.env.HOST || '127.0.0.1');
process.on('SIGTERM',()=>server.close(()=>process.exit(0)));
