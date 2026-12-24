const express = require('express');
const app = express();
app.get('/', (_, res) => res.json({ok:true,pid:process.pid,port:Number(process.env.PORT||3000)}));
const server = app.listen(Number(process.env.PORT||3000),process.env.HOST||'127.0.0.1');
process.on('SIGTERM',()=>server.close(()=>process.exit(0)));
