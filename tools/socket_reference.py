"""Capture outbound frames from the pinned Python SDK without a network connection."""
import json
from pathlib import Path
import sys

from openai.resources.live.live import LiveConnection
from openai.resources.live.sideband import SidebandConnection
from openai.resources.realtime.realtime import RealtimeConnection
from openai.resources.realtime.translations.translations import TranslationsConnection
from openai.resources.responses.responses import ResponsesConnection


class Frames(list):
    def send(self, text):
        self.append(json.loads(text))


def capture():
    frames = {key: Frames() for key in ('live', 'sideband', 'realtime', 'responses', 'translation')}
    item = dict(type='function_call_output', call_id='call', output='ok')
    live = LiveConnection(frames['live'])
    live.session.start(session={'model': 'm'})
    live.session.update(session={})
    live.session.input_audio.append(audio='AQI=')
    live.session.input_audio.mute()
    live.session.input_audio.unmute()
    live.session.output_audio.fixture.play(audio='AQI=')
    live.session.instructions.append(content='hello', delegation_id=None, event_id='1')
    live.session.thinking.append(content='', delegation_id='d', event_id='2')
    live.session.commentary.append(content='done', delegation_id='d', event_id='3')
    live.decision.create(event_id='4')
    live.decision.item.create(item=item)
    live.decision.item.delete(item_id='id')
    live.response.item.create(item=item)
    live.response.create()
    live.session.close()

    sideband = SidebandConnection(frames['sideband'])
    sideband.transport.dtmf.send(event='1', event_id='dtmf')

    realtime = RealtimeConnection(frames['realtime'])
    realtime.session.update(session={'type': 'realtime'})
    realtime.input_audio_buffer.append(audio='AQI=')
    realtime.input_audio_buffer.commit()
    realtime.input_audio_buffer.clear()
    realtime.output_audio_buffer.clear()
    realtime.response.create(response={'output_modalities': ['text']})
    realtime.response.cancel(response_id='r')
    realtime.conversation.item.create(item=item, previous_item_id='previous')
    realtime.conversation.item.retrieve(item_id='id')
    realtime.conversation.item.truncate(item_id='id', content_index=0, audio_end_ms=700)
    realtime.conversation.item.delete(item_id='id')

    translation = TranslationsConnection(frames['translation'])
    translation.session.update(session={'audio': {'output': {'language': 'fr'}}})
    translation.session.input_audio_buffer.append(audio='AQI=')
    translation.session.close()

    responses = ResponsesConnection(frames['responses'])
    responses.response.create(model='m', input='q', previous_response_id='r')
    responses.response.steer(input='q2', previous_response_id='r')
    responses.content_part_buffer.create(buffer_id='clip', stream_id='lane',
        content={'type': 'input_audio', 'format': {'type': 'audio/pcm', 'sample_rate': 24000}})
    responses.content_part_buffer.append(buffer_id='clip', stream_id='lane', data='AQI=')
    responses.content_part_buffer.delete(buffer_id='clip', stream_id='lane')
    responses.response.create(model='m', store=False, input=[{'role': 'user', 'content': [
        {'type': 'input_text', 'text': 'Describe the clip'},
        {'type': 'content_part_buffer_reference', 'buffer_id': 'tone'},
    ]}])
    return frames


if __name__ == '__main__':
    result = json.dumps(capture(), indent=2, sort_keys=True) + '\n'
    path = Path(__file__).resolve().parents[1] / 'openai-client/src/test/resources/socket-frames.json'
    if '--check' in sys.argv:
        if result != path.read_text():
            sys.exit('Python WebSocket frames changed')
    else:
        path.write_text(result)
