"""Capture the pinned Python SDK's HTTP requests without a network connection."""
import ast
import inspect
import json
import sys
from pathlib import Path
from textwrap import dedent

import httpx2
import openai
from openai._resource import SyncAPIResource

ROOT = Path(__file__).resolve().parents[1]


def resources(client, prefix=''):
    for name in sorted(dir(type(client))):
        if name.startswith('_') or name.startswith('with_'):
            continue
        member = getattr(client, name)
        if isinstance(member, SyncAPIResource):
            yield from resources(member, prefix + name + '.')
        elif prefix and inspect.ismethod(member):
            yield prefix + name, member


def endpoint(fn):
    code = ast.parse(dedent(inspect.getsource(fn)))
    for call in ast.walk(code):
        if not isinstance(call, ast.Call):
            continue
        action = ast.unparse(call.func)
        if action not in ('self._post', 'self._get', 'self._delete', 'self._get_api_list'):
            continue
        template = call.args[0]
        if isinstance(template, ast.Call):
            template = template.args[0]
        options = {k.arg: k.value for k in call.keywords}
        page = options.get('page')
        method = ast.literal_eval(options['method']) if 'method' in options else action.split('_')[1]
        return method.upper(), ast.literal_eval(template), ast.unparse(page).split('[')[0] if page else ''


def sample(name, param):
    annotation = param.annotation
    if annotation == 'int':
        return 123
    if annotation == 'bool':
        return True
    if 'FileTypes' in annotation or name in ('video', 'image'):
        return ('test.bin', b'contents', 'application/octet-stream')
    if annotation.startswith(('List[', 'Sequence', 'Iterable')):
        return []
    if annotation.startswith('Literal['):
        return annotation.split("'")[1]
    if '_params.' in annotation or 'Dict[' in annotation:
        return {}
    return 'sample_' + name


def normalize(request):
    from email.parser import BytesParser
    headers = request.headers
    result = dict(admin=headers['authorization'] == 'Bearer admin')
    if 'openai-beta' in headers:
        result['beta'] = headers['openai-beta']
    if headers['accept'] != 'application/json':
        result['accept'] = headers['accept']
    query = dict(request.url.params)
    if query:
        result['query'] = query
    content = request.read()
    mime = headers.get('content-type', '')
    if mime.startswith('multipart/form-data'):
        parts = BytesParser().parsebytes(f'Content-Type: {mime}\r\n\r\n'.encode() + content).get_payload()
        result['parts'] = []
        for part in parts:
            key = part.get_param('name', header='Content-Disposition')
            value = part.get_payload(decode=True).decode()
            if part.get_filename() or part.get('Content-Type'):
                result['parts'].append([key, part.get_filename(), part.get_content_type(), value])
            else:
                result.setdefault('body', {})[key] = value
    elif content:
        result['body'] = json.loads(content) if mime.startswith('application/json') else content.decode()
    return result


def capture():
    import re
    assert openai.__version__ == '3.65.0'
    requests = []

    class Captured(BaseException):
        pass

    def mock(request):
        requests.append(request)
        raise Captured()

    client = openai.OpenAI(api_key='project', admin_api_key='admin', base_url='https://example.invalid',
                           http_client=httpx2.Client(transport=httpx2.MockTransport(mock)))
    routes = {}
    helpers = []
    for name, fn in resources(client):
        operation = endpoint(fn)
        if not operation:
            helpers.append(name)
            continue
        method, template, page = operation
        args = {k: sample(k, p) for k, p in inspect.signature(fn).parameters.items() if p.default == p.empty}
        overloaded = {
            'admin.organization.external_keys.create': 'external_id kms_arn name role_arn type',
            'audio.voices.create': 'name prompt type',
            'beta.agents.automations.create': 'name run_at target type',
            'beta.agents.environments.files.create': 'file_id path type',
        }
        for key in overloaded.get(name, '').split():
            args.setdefault(key, 'sample_' + key)
        try:
            fn(**args)
        except Captured:
            pass
        request = requests.pop()
        path = template.split('?')[0]
        assert (request.method, request.url.path) == (method, path.format(**args)), name
        assert all(args[k] == 'sample_' + k for k in re.findall(r'{(\w+)}', path))
        routes[name] = dict(method=method, path=template, page=page, **normalize(request))
    client.close()
    return dict(operations=routes, helpers=helpers, responses=responses())


def responses():
    """Compare the SDKs on raw output, streaming order, and a typed HTTP failure."""
    response = dict(id='resp_1', object='response', status='completed', output=[], custom=None)
    events = [dict(type='response.output_text.delta', item_id='item', output_index=0,
                   content_index=0, sequence_number=i, delta=text, logprobs=[])
              for i, text in enumerate(['Привет, ', 'мир'])]
    events.append(dict(type='response.completed', sequence_number=2, response=response))
    stream = ''.join('data: ' + json.dumps(e) + '\n\n' for e in events) + 'data: [DONE]\n\n'
    error = dict(error=dict(message='Bad model', param='model', code='invalid_model',
                            type='invalid_request_error'))
    replies = iter([httpx2.Response(200, json=response),
                    httpx2.Response(200, text=stream, headers={'content-type': 'text/event-stream'}),
                    httpx2.Response(400, json=error, headers={'x-request-id': 'req_bad'})])
    transport = httpx2.MockTransport(lambda r: next(replies))
    with openai.OpenAI(api_key='project', http_client=httpx2.Client(transport=transport)) as client:
        parsed = client.responses.create(model='test', input='hi').to_dict()
        ordered = [e.to_dict() for e in client.responses.create(model='test', input='hi', stream=True)]
        try:
            client.responses.create(model='test', input='hi')
        except openai.BadRequestError as failure:
            return dict(response=response, parsed=parsed, stream=stream, ordered=ordered, error=error,
                        code=failure.code, status=failure.status_code, requestId=failure.request_id)
        raise AssertionError('Expected BadRequestError')


if __name__ == '__main__':
    reference = json.dumps(capture(), indent=2, sort_keys=True) + '\n'
    file = ROOT/'spec/python.json'
    if '--check' in sys.argv:
        if file.read_text() != reference:
            sys.exit('Python SDK reference has changed')
    else:
        file.write_text(reference)
