#!/usr/bin/env python3
"""Generate Kotlin HTTP resources and parity index from pinned offline references."""
import collections
import hashlib
import json
import re
import sys

from models import ROOT, SPEC, pascal, request_model, response_model, query_model, event_model

REVISION = 'a87fd4c77133a1d3142804403c8c277d9bfe85e4'
SHA256 = '86444d413be5a18dbd7e04c81cd476457c7230189f03fcc546a53328864bc8d7'
JSON = 'application/json'
SSE = 'text/event-stream'
FORM = 'multipart/form-data'
PAGE = {
    'SyncCursorPage': 'CURSOR',
    'SyncConversationCursorPage': 'CONVERSATION',
    'SyncNextCursorPage': 'NEXT_CURSOR',
    'SyncTokenPage': 'TOKEN',
    'SyncPage': 'NONE',
}


def camel(name):
    return name[0] + pascal(name)[1:]


def resource(name):
    return pascal(name) + 'Resource'


def operations():
    routes = json.loads((ROOT/'spec/python.json').read_text())['operations']
    # Published OpenAPI operations absent in openai-python 3.74.1.
    for suffix in ('', '/api_key_settings', '/service_tier_settings'):
        for verb, action in [('GET', 'retrieve'), ('POST', 'update')]:
            name = 'admin.organization' + suffix.replace('/', '.') + '.' + action
            assert name not in routes
            routes[name] = dict(method=verb, path='/organization'+suffix, admin=True, specOnly=True)

    for prefix, path in [('', ''), ('projects.', '/projects/{project_id}')]:
        name = f'admin.organization.{prefix}api_key_expiry_policy.retrieve'
        assert name not in routes
        routes[name] = dict(method='GET', path=f'/organization{path}/api_key_expiry_policy',
                            admin=True, specOnly=True)

    declared = {(method.upper(), path) for path, path_item in SPEC['paths'].items()
                for method, op in path_item.items() if isinstance(op, dict) and 'operationId' in op}
    actual = {(r['method'], r['path']) for r in routes.values()}
    assert actual == declared, (actual - declared, declared - actual)
    return routes


def methods(name, route):
    path = route['path']
    verb = route['method']
    item = SPEC['paths'][path]
    op = item[verb.lower()]
    key = op['operationId']
    fn = camel(name.split('.')[-1])
    url = re.sub(r'{(\w+)}', lambda m: '${pathSegment('+camel(m[1])+')}', path.split('?')[0])
    params = {camel(p): 'String' for p in re.findall(r'{(\w+)}', path)}
    req = op.get('requestBody', {}).get('content', {})
    res = {k: v.get('schema') for status, r in op['responses'].items()
           if status.startswith('2') for k, v in r.get('content', {}).items()}
    media_types = {mime: request_model(key, v.get('schema')) for mime, v in req.items()}
    body_types = set(media_types.values()) - {None}
    query_type = query_model(key, item.get('parameters', []) + op.get('parameters', []))
    output = response_model(key, res[JSON]) if JSON in res else None
    headers = {header: route[field] for field, header in [('beta','OpenAI-Beta'), ('accept','Accept')] if field in route}

    def options(extra=None):
        fields = []
        if route['admin']:
            fields.append('admin = true')
        merged = headers | (extra or {})
        if merged:
            pairs = ', '.join(f'"{k}" to "{v}"' for k,v in merged.items())
            fields.append(f'headers = mapOf({pairs}) + options.headers')
        return 'options.copy('+', '.join(fields)+')' if fields else 'options'

    def signature(args):
        return ', '.join(f'{arg}: {t}' for arg,t in args.items())

    if 'application/sdp' in req:
        yield '''    private fun offerParts(body: JsonObject): List<FilePart> = buildList {
        body["sdp"]?.let { add(FilePart("sdp", null, it.jsonPrimitive.content.encodeToByteArray(), "application/sdp")) }
        body["session"]?.let { add(FilePart("session", null, it.toString().encodeToByteArray(), "application/json")) }
    }
'''
        yield f'''    /** POST /realtime/calls with a raw SDP offer. */
    suspend fun create(sdp: String, query: JsonObject? = null, options: RequestOptions = RequestOptions()): ApiResponse =
        client.request("POST", "/realtime/calls", JsonPrimitive(sdp), query, {options({"Content-Type":"application/sdp"})})
'''
    if req:
        params['body'] = 'JsonObject'
        if not op['requestBody'].get('required') or FORM in req:
            params['body'] += ' = JsonObject(emptyMap())'
    if FORM in req:
        params['files'] = 'List<FilePart>? = null' if JSON in req else 'List<FilePart> = emptyList()'
    params['query'] = 'JsonObject? = null'
    params['options'] = 'RequestOptions = RequestOptions()'

    def make(action, kind, result, call):
        prefix = 'suspend ' if kind == 'request' else ''
        yield f'''    /** {verb} {path} */
    {prefix}fun {action}({signature(params)}): {result} =
        {call}
'''
        overloads = [dict(body=t) for t in sorted(body_types)]
        if query_type:
            overloads += [dict(query=query_type, **body) for body in [{}, *overloads]]
        for typed in overloads:
            args = ', '.join(k + ('.json' if k in typed else '') for k in params)
            fields = params | typed
            if FORM in req and JSON in req and media_types[FORM] != media_types[JSON] and typed.get('body') == media_types[FORM]:
                fields['files'] = 'List<FilePart> = emptyList()'
            yield f'''    {prefix}fun {action}({signature(fields)}): {result} =
        {action}({args})
'''

    def invoke(kind):
        body = 'body' if req else 'null'
        query = 'query'
        flags = []
        if '?beta=true' in path:
            flags.append('"beta" to JsonPrimitive(true)')
        if kind == 'stream' and fn != 'stream':
            flag = '"stream_format" to JsonPrimitive("sse")' if path == '/audio/speech' else '"stream" to JsonPrimitive(true)'
            if req:
                body = f'JsonObject(body + ({flag}))'
            else:
                flags.append(flag)
        if flags:
            query = 'JsonObject(query.orEmpty() + mapOf(' + ', '.join(flags) + '))'
        files = ', files' if FORM in req else ''
        if 'application/sdp' in req:
            body = 'JsonObject(body - "sdp" - "session")'
            files = ', offerParts(body) + files'
        opts = options({'Accept': SSE} if kind == 'stream' else None)
        page = ', pagination = Pagination.' + PAGE[route['page']] if kind == 'pages' else ''
        return f'client.{kind}("{verb}", "{url}", {body}, {query}, {opts}{files}{page})'

    if set(res) != {SSE}:
        call = invoke('request')
        yield from make(fn, 'request', output or 'ApiResponse',
                        f'{output}({call}.json().jsonObject)' if output else call)
        if 'text/plain' in res:
            yield from make(fn+'Text', 'request', 'String', call+'.bytes.decodeToString()')
        if not output and res:
            yield from make(fn+'Bytes', 'bytes', 'Flow<ByteArray>', invoke('bytes'))
    if route.get('page'):
        assert output
        yield from make(fn+'Pages', 'pages', f'Flow<{output}>', invoke('pages') + f'.map {{ {output}(it) }}')
    if SSE in res:
        event = event_model(key, res[SSE])
        assert event, key
        stream_fn = 'stream' if fn in ('create','stream') else fn+'Stream'
        data = 'it.json().jsonObject'
        if path.startswith('/agents/sessions'):
            data = 'Json.parseToJsonElement(it.data).jsonObject'
        if path.startswith('/threads'):
            data = 'buildJsonObject { put("event", it.event); put("data", it.json()) }'
        yield from make(stream_fn, 'stream', f'Flow<{event}>',
                        invoke('stream') + f'.map {{ {event}({data}) }}')


def generate():
    code = ['''// Generated by tools/resources.py. Do not edit.
package dev.oai.client

import dev.oai.client.models.*
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.serialization.json.*
''']
    children = collections.defaultdict(set)
    actions = collections.defaultdict(list)
    index = ['operationId\tmethod\tpath\tpython\tkotlin\ttest']
    for name, route in sorted(operations().items()):
        parts = name.split('.')
        for i, part in enumerate(parts[:-1]):
            children['.'.join(parts[:i])].add(part)
        actions['.'.join(parts[:-1])].extend(methods(name,route))
        verb, path = route['method'], route['path']
        key = SPEC['paths'][path][verb.lower()]['operationId']
        index.append('\t'.join([key, verb, path, '-' if route.get('specOnly') else name,
                                 '.'.join(map(camel,parts)), 'ResourceParityTest']))
    for name in sorted(set(children) | set(actions)):
        code.append('sealed interface OpenAIResources {' if not name else
                    f'class {resource(name)} internal constructor(internal val client: OpenAIClient) {{')
        for child in sorted(children[name]):
            t = resource(name+'.'+child)
            code.append(f'    val {camel(child)}: {t} get() = {t}({"client" if name else "this as OpenAIClient"})')
        code.extend(actions[name])
        code.append('}\n')
    return {
        ROOT/'openai-client/src/main/kotlin/dev/oai/client/Resources.kt': '\n'.join(code),
        ROOT/'spec/operations.tsv': '\n'.join(index)+'\n',
    }


if __name__ == '__main__':
    assert hashlib.sha256((ROOT/'spec/openapi.json').read_bytes()).hexdigest() == SHA256
    for file, content in generate().items():
        if '--check' in sys.argv:
            if file.read_text() != content:
                sys.exit(f'Out of date: {file}')
        else:
            file.write_text(content)
