import 'dart:async';
import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import 'platform.dart';
import 'remote_access.dart';

void main() => runApp(const NodeHostApp());

class NodeHostApp extends StatelessWidget {
  const NodeHostApp({super.key});
  @override
  Widget build(BuildContext context) => MaterialApp(
    title: 'NodeHost',
    debugShowCheckedModeBanner: false,
    theme: ThemeData(useMaterial3: true, colorSchemeSeed: const Color(0xff187a62),
      brightness: Brightness.light),
    darkTheme: ThemeData(useMaterial3: true, colorSchemeSeed: const Color(0xff5fcda8),
      brightness: Brightness.dark),
    home: const Dashboard(),
  );
}

class Dashboard extends StatefulWidget {
  const Dashboard({super.key});
  @override
  State<Dashboard> createState() => _DashboardState();
}

class _DashboardState extends State<Dashboard> {
  List<Map<String,dynamic>> projects = [];
  Map<String,dynamic> runtime = {};
  Timer? timer;
  bool loading = true, refreshing = false, importing = false;
  String? failure;
  final pending = <String>{};

  @override
  void initState() {
    super.initState();
    refresh();
    timer = Timer.periodic(const Duration(seconds: 2), (_) => refresh());
  }
  @override
  void dispose() { timer?.cancel(); super.dispose(); }
  Future<void> refresh() async {
    if (refreshing) return;
    refreshing = true;
    try {
      final data = await NodeHost.projects();
      final info = NodeHost.map(await NodeHost.call('runtime.info'));
      if (mounted) setState(() { projects = data; runtime = info; loading = false; failure = null; });
    } catch (e) {
      if (mounted) setState(() { loading = false; failure = message(e); });
    } finally { refreshing = false; }
  }

  void toast(String text) {
    if (mounted) ScaffoldMessenger.of(context).showSnackBar(SnackBar(content: Text(text)));
  }

  Future<void> action(String method, Map<String,dynamic> item) async {
    final id = item['id'] as String;
    if (pending.contains(id)) return;
    setState(() => pending.add(id));
    try { await NodeHost.call(method, {'id':id}); }
    catch(e) { toast(message(e)); }
    finally { if (mounted) setState(() => pending.remove(id)); await refresh(); }
  }

  Future<void> importProject() async {
    setState(() => importing = true);
    String? inspection;
    try {
      final uri = await NodeHost.call('project.pick');
      if (uri == null) return;
      final metadata = NodeHost.map(await NodeHost.call('project.inspect', {'uri':uri}));
      inspection = metadata['inspectionId'] as String;
      if (!mounted) return;
      final config = await Navigator.of(context).push<Map<String,dynamic>>(
        MaterialPageRoute(builder: (_) => ConfigScreen(metadata: metadata)));
      if (config == null) return;
      final id = await NodeHost.call('project.commit', {'inspectionId':inspection, 'config':config});
      inspection = null;
      toast('Project imported');
      await refresh();
      if (config['install'] == true && metadata['hasDependencies'] == true) {
        await action('deps.install', {'id':id});
      }
    } catch(e) { toast(message(e)); }
    finally {
      if (inspection != null) {
        try { await NodeHost.call('project.discard', {'inspectionId':inspection}); } catch (_) {}
      }
      if (mounted) setState(() => importing = false);
    }
  }

  Future<bool> confirm(String title, String body) async =>
    await showDialog<bool>(context:context,builder:(c)=>AlertDialog(title:Text(title),content:Text(body),
      actions:[TextButton(onPressed:()=>Navigator.pop(c,false),child:const Text('Cancel')),
        FilledButton(onPressed:()=>Navigator.pop(c,true),child:const Text('Confirm'))])) ?? false;

  Future<void> edit(Map<String,dynamic> p) async {
    final cfg = await Navigator.of(context).push<Map<String,dynamic>>(
      MaterialPageRoute(builder: (_) => ConfigScreen(metadata:p, editing:true)));
    if (cfg == null) return;
    try { await NodeHost.call('project.update', {'id':p['id'],'config':cfg}); await refresh(); }
    catch(e) { toast(message(e)); }
  }
  @override
  Widget build(BuildContext context) {
    final running = projects.where((p)=>p['state']=='RUNNING').length;
    final active = projects.where((p)=>!['STOPPED','FAILED'].contains(p['state'])).length;
    return Scaffold(
      appBar: AppBar(title: const Text('NodeHost',style:TextStyle(fontWeight:FontWeight.w700)),
        actions:[IconButton(tooltip:'Stop all processes',onPressed:active==0?null:() async {
          if (await confirm('Stop all?', 'All running tunnels, servers and installations will stop.')) {
            try { await NodeHost.call('server.stopAll'); await refresh(); } catch(e) { toast(message(e)); }
          }
        },icon:const Icon(Icons.stop_circle_outlined)),
        IconButton(tooltip:'Runtime details',onPressed:()=>showDialog(context:context,builder:(c)=>AlertDialog(
          title:const Text('Runtime'),content:Text('ABI: ${runtime['abi'] ?? 'Unknown'}\nNode: ${runtime['available']==true?'Packaged':'Missing'}\nnpm: ${runtime['npmAvailable']==true?'Packaged':'Missing'}\nConcurrent processes: 3\n\nOnly trusted Node projects should be imported.'),
          actions:[TextButton(onPressed:()=>Navigator.pop(c),child:const Text('Close'))])),icon:const Icon(Icons.info_outline))]),
      floatingActionButton: FloatingActionButton.extended(onPressed:importing?null:importProject,
        icon:importing?const SizedBox(width:20,height:20,child:CircularProgressIndicator(strokeWidth:2)):const Icon(Icons.add),
        label:Text(importing?'Importing…':'Import ZIP')),
      body: loading?const Center(child:CircularProgressIndicator()):RefreshIndicator(onRefresh:refresh,
        child:ListView(padding:const EdgeInsets.fromLTRB(16,8,16,100),children:[
          Row(children:[Expanded(child:metric('Projects',projects.length)),const SizedBox(width:8),Expanded(child:metric('Running',running)),const SizedBox(width:8),Expanded(child:metric('Active',active))]),
          if(failure!=null) Card(child:Padding(padding:const EdgeInsets.all(16),child:Text(failure!))),
          if(runtime['available']!=true) Card(color:Theme.of(context).colorScheme.errorContainer,
            child:const ListTile(leading:Icon(Icons.warning_amber_rounded),title:Text('Node runtime not packaged'),
              subtitle:Text('Import and configure projects now. Follow the README to bundle Android Node.js before starting servers.'))),
          const Padding(padding:EdgeInsets.only(top:24,bottom:12),child:Text('Your servers',style:TextStyle(fontSize:20,fontWeight:FontWeight.w600))),
          if(projects.isEmpty) const Padding(padding:EdgeInsets.symmetric(vertical:50),child:Column(children:[
            Icon(Icons.dns_outlined,size:56),SizedBox(height:12),Text('No projects yet',style:TextStyle(fontSize:18)),
            Text('Import a ZIP containing package.json.')])),
          ...projects.map(serverCard),
        ])));
  }
  void openRemoteAccess(Map<String, dynamic> project) {
    Navigator.push(context, MaterialPageRoute(builder: (context) => RemoteAccessScreen(
      project: project,
      openLogs: () => Navigator.push(context, MaterialPageRoute(
        builder: (_) => LogsScreen(project: project, tunnel: true),
      )),
    )));
  }

  Widget metric(String label,int value)=>Card(child:Padding(padding:const EdgeInsets.all(14),child:Column(crossAxisAlignment:CrossAxisAlignment.start,
    children:[Text(label),Text('$value',style:Theme.of(context).textTheme.headlineMedium)])));
  Widget serverCard(Map<String,dynamic> p) {
    final state=p['state'] as String, id=p['id'] as String;
    final idle=['STOPPED','FAILED'].contains(state);
    final blocked=pending.contains(id);
    final url='http://127.0.0.1:${p['port']}';
    final color=state=='RUNNING'?const Color(0xff21885d):state=='FAILED'?Theme.of(context).colorScheme.error:Theme.of(context).colorScheme.onSurfaceVariant;
    return Card(margin:const EdgeInsets.only(bottom:12),child:Padding(padding:const EdgeInsets.all(14),child:Column(crossAxisAlignment:CrossAxisAlignment.start,children:[
      Row(children:[const Icon(Icons.dns_outlined,size:28),const SizedBox(width:12),
        Expanded(child:Column(crossAxisAlignment:CrossAxisAlignment.start,children:[Text('${p['name']}',style:Theme.of(context).textTheme.titleMedium),
          Text('${p['entryPath']} · Port ${p['port']}',style:Theme.of(context).textTheme.bodySmall)])),
        Text(state,style:TextStyle(color:color,fontWeight:FontWeight.bold,fontSize:11))]),
      const SizedBox(height:10),
      Row(children:[Expanded(child:Text(url)),IconButton(tooltip:'Copy URL',onPressed:(){Clipboard.setData(ClipboardData(text:url));toast('URL copied');},icon:const Icon(Icons.copy,size:18))]),
      Text('Dependencies: ${p['dependencyState']} · Uptime: ${p['uptimeSeconds']}s',style:Theme.of(context).textTheme.bodySmall),
      if(p['error']!=null) Padding(padding:const EdgeInsets.only(top:8),child:Text('${p['error']}',style:TextStyle(color:Theme.of(context).colorScheme.error))),
      const Divider(),
      Wrap(spacing:5,runSpacing:4,children:[
        FilledButton.tonalIcon(onPressed:blocked||state=='STOPPING'?null:()=>action(idle?'server.start':'server.stop',p),
          icon:Icon(idle?Icons.play_arrow:Icons.stop),label:Text(idle?'Start':'Stop')),
        if(state=='RUNNING') IconButton(tooltip:'Restart',onPressed:blocked?null:()=>action('server.restart',p),icon:const Icon(Icons.restart_alt)),
        IconButton(tooltip:'Remote Access',onPressed:()=>openRemoteAccess(p),icon:const Icon(Icons.public)),
        IconButton(tooltip:'Live logs',onPressed:()=>Navigator.push(context,MaterialPageRoute(builder:(_)=>LogsScreen(project:p))),icon:const Icon(Icons.terminal)),
        PopupMenuButton<String>(enabled:idle&&!blocked,onSelected:(item) async {
          if(item=='edit') await edit(p);
          if(item=='install') await action('deps.install',p);
          if(item=='export' && await confirm('Export source?', 'Dependencies, Git metadata and .env files are skipped. Other source files may still contain secrets.')) {
            try {
              final uri=await NodeHost.call('project.exportDestination');
              if(uri!=null){await NodeHost.call('project.export',{'id':id,'uri':uri});toast('Source exported');}
            }catch(e){toast(message(e));}
          }
          if(item=='delete' && await confirm('Delete project?', 'Source, dependencies and logs will be removed permanently.')) await action('project.delete',p);
        },itemBuilder:(_)=>const [PopupMenuItem(value:'edit',child:Text('Edit configuration')),PopupMenuItem(value:'install',child:Text('Install dependencies')),PopupMenuItem(value:'export',child:Text('Export source ZIP')),PopupMenuItem(value:'delete',child:Text('Delete project'))]),
      ])
    ])));
  }
}

String message(Object e)=>e is PlatformException?e.message??e.code:e.toString();

class ConfigScreen extends StatefulWidget {
  final Map<String,dynamic> metadata;
  final bool editing;
  const ConfigScreen({super.key,required this.metadata,this.editing=false});
  @override
  State<ConfigScreen> createState()=>_ConfigScreenState();
}
class _ConfigScreenState extends State<ConfigScreen> {
  final form=GlobalKey<FormState>();
  late final TextEditingController name,port,entry,env;
  late String host;
  bool trusted=false, install=true;
  @override
  void initState(){
    super.initState();final m=widget.metadata;
    final entries=(m['entries'] as List?)??[];
    name=TextEditingController(text:m['name']?.toString()??'');
    port=TextEditingController(text:m['port']?.toString()??'3000');
    entry=TextEditingController(text:m['entryPath']?.toString()??(entries.isEmpty?'':entries.first.toString()));
    env=TextEditingController(text:((m['environment'] as Map?)??{}).entries.map((e)=>'${e.key}=${e.value}').join('\n'));
    host=m['host']?.toString()??'127.0.0.1';
  }
  @override
  void dispose(){name.dispose();port.dispose();entry.dispose();env.dispose();super.dispose();}
  void save(){
    if(!form.currentState!.validate())return;
    final vars=<String,String>{};
    for(final row in env.text.split('\n')){
      if(row.trim().isEmpty)continue;
      final i=row.indexOf('=');
      if(i<=0){ScaffoldMessenger.of(context).showSnackBar(const SnackBar(content:Text('Use KEY=value for environment variables.')));return;}
      vars[row.substring(0,i).trim()]=row.substring(i+1);
    }
    Navigator.pop(context,{'name':name.text.trim(),'port':int.parse(port.text),'entryPath':entry.text.trim(),'host':host,'environment':vars,'install':install});
  }
  @override
  Widget build(BuildContext context){
    final scripts=(widget.metadata['scripts'] as Map?)??{};
    final entries=(widget.metadata['entries'] as List?)??[];
    return Scaffold(appBar:AppBar(title:Text(widget.editing?'Edit project':'Configure project')),
      body:Form(key:form,child:ListView(padding:const EdgeInsets.all(20),children:[
        if(!widget.editing) ...[
          Text('${widget.metadata['name']}  ${widget.metadata['version']}',style:Theme.of(context).textTheme.headlineSmall),
          if(scripts.isNotEmpty) Text(scripts.entries.map((e)=>'${e.key}: ${e.value}').join('\n')),
          const SizedBox(height:20),
        ],
        TextFormField(controller:name,decoration:const InputDecoration(labelText:'Project name',border:OutlineInputBorder()),validator:(s)=>s==null||s.trim().isEmpty?'Required':null),
        const SizedBox(height:14),
        TextFormField(controller:port,keyboardType:TextInputType.number,decoration:const InputDecoration(labelText:'Port',border:OutlineInputBorder()),validator:(s){final n=int.tryParse(s??'');return n==null||n<1024||n>65535?'Enter 1024–65535':null;}),
        const SizedBox(height:14),
        TextFormField(controller:entry,decoration:const InputDecoration(labelText:'Node entry file',hintText:'server.js',border:OutlineInputBorder()),validator:(s)=>s==null||s.trim().isEmpty?'Required':null),
        if(entries.isNotEmpty) Wrap(spacing:8,children:entries.map((e)=>ActionChip(label:Text(e.toString()),onPressed:()=>entry.text=e.toString())).toList()),
        const SizedBox(height:14),
        DropdownButtonFormField<String>(value:host,decoration:const InputDecoration(labelText:'Network binding',border:OutlineInputBorder()),items:const [
          DropdownMenuItem(value:'127.0.0.1',child:Text('Localhost only')),DropdownMenuItem(value:'0.0.0.0',child:Text('All interfaces (LAN)'))],onChanged:(v)=>setState(()=>host=v!)),
        const SizedBox(height:10),
        const Text('PORT and HOST are passed as environment variables. The imported code must respect them. LAN access exposes the project to nearby network devices.'),
        const SizedBox(height:14),
        TextFormField(controller:env,maxLines:4,decoration:const InputDecoration(labelText:'Environment variables (KEY=value)',border:OutlineInputBorder(),helperText:'Stored locally in plaintext in this prototype.')),
        if(!widget.editing) SwitchListTile(value:install,onChanged:(v)=>setState(()=>install=v),title:const Text('Install required npm dependencies'),subtitle:const Text('Lifecycle scripts disabled')),
        CheckboxListTile(value:trusted,onChanged:(v)=>setState(()=>trusted=v??false),title:const Text('I trust this project and its dependencies'),subtitle:const Text('Imported code can access other NodeHost projects. This is not a security sandbox.')),
        FilledButton(onPressed:trusted?save:null,child:Text(widget.editing?'Save changes':'Import project')),
      ])));
  }
}

class LogsScreen extends StatefulWidget {
  final Map<String,dynamic> project;
  final bool tunnel;
  const LogsScreen({super.key,required this.project,this.tunnel=false});
  @override
  State<LogsScreen> createState()=>_LogsScreenState();
}
class _LogsScreenState extends State<LogsScreen>{
  Timer? timer;String logs='';bool paused=false,busy=false;final scroll=ScrollController();
  @override
  void initState(){super.initState();refresh();timer=Timer.periodic(const Duration(seconds:1),(_){if(!paused)refresh();});}
  Future<void> refresh() async{
    if(busy)return;busy=true;
    try{final value=await NodeHost.call(widget.tunnel ? 'tunnel.logs.read' : 'logs.read',{'id':widget.project['id']});
      if(mounted){setState(()=>logs=value as String);WidgetsBinding.instance.addPostFrameCallback((_){if(mounted&&scroll.hasClients&&!paused)scroll.jumpTo(scroll.position.maxScrollExtent);});}
    }catch(e){if(mounted)setState(()=>logs=message(e));}finally{busy=false;}
  }
  @override
  void dispose(){timer?.cancel();scroll.dispose();super.dispose();}
  @override
  Widget build(BuildContext context)=>Scaffold(appBar:AppBar(title:Text('${widget.project['name']}${widget.tunnel ? ' tunnel' : ''} logs'),actions:[
    IconButton(tooltip:paused?'Resume':'Pause',onPressed:()=>setState(()=>paused=!paused),icon:Icon(paused?Icons.play_arrow:Icons.pause)),
    IconButton(tooltip:'Copy logs',onPressed:()=>Clipboard.setData(ClipboardData(text:logs)),icon:const Icon(Icons.copy))]),
    body:Container(color:const Color(0xff101916),width:double.infinity,child:SingleChildScrollView(controller:scroll,padding:const EdgeInsets.all(16),
      child:SelectableText(logs.isEmpty?'No logs yet.':logs,style:const TextStyle(fontFamily:'monospace',fontSize:12,color:Color(0xffb9e6ce))))));
}
