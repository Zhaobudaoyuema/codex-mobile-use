import asyncio
import time
import uuid
import pytest
from fastapi.testclient import TestClient
from fastapi import HTTPException
from server.main import create_app
from server.sms import SmsInbox, SmsEvent, otp_candidates


def event(**kw):
    return dict(event_id=str(uuid.uuid4()), sender='10690000', body='【测试服务】您的验证码123456，10分钟有效。',
                received_at=time.time(), sent_at=time.time(), **kw)


@pytest.fixture
def setup(monkeypatch):
    monkeypatch.setenv('NAMI_MOBILE_OPERATOR_TOKEN', 'test-operator')
    app = create_app()
    with TestClient(app) as c:
        grant = c.post('/api/mobile/devices/register', json={'target_id':'sms-phone'}).json()
        yield c, {'X-Device-Key': grant['device_key']}, {'Authorization':'Bearer test-operator'}


BASE = '/api/mobile/targets/sms-phone/sms'


def test_sms_auth_is_mandatory_even_without_operator_config(setup, monkeypatch):
    c, device, operator = setup
    assert c.get(BASE).status_code == 401
    assert c.get(BASE+'/status').status_code == 401
    assert c.post(BASE+'/events', json=event()).status_code == 401
    monkeypatch.delenv('NAMI_MOBILE_OPERATOR_TOKEN')
    assert c.get(BASE, headers=operator).status_code == 401


def test_retry_dedup_test_isolation_and_cursor(setup):
    c, device, operator = setup
    cursor = c.get(BASE+'/status', headers=operator).json()['cursor']
    e = event()
    assert c.post(BASE+'/events', json=e, headers=device).json()['duplicate'] is False
    assert c.post(BASE+'/events', json=e, headers=device).json()['duplicate'] is True
    assert c.post(BASE+'/events', json=event(test=True), headers=device).status_code == 200
    response = c.get(BASE, headers=operator, params={'after':cursor})
    assert response.headers['cache-control'] == 'no-store'
    body = response.json()
    assert len(body['events']) == 1
    assert body['events'][0]['otp_candidates'] == ['123456']
    assert not c.get(BASE, headers=operator, params={'after':body['next_cursor']}).json()['events']
    assert len(c.get(BASE, headers=operator, params={'include_test':True}).json()['events']) == 2
    assert c.get(BASE, headers=operator, params={'sender':'other'}).json()['events'] == []
    assert c.get(BASE, headers=operator, params={'after':'old:1'}).status_code == 409


def test_invalid_and_expired_payloads_not_echoed(setup):
    c, device, operator = setup
    e = event(); e['received_at'] -= 601
    assert c.post(BASE+'/events', json=e, headers=device).status_code == 422
    e['received_at'] = time.time() + 120
    assert c.post(BASE+'/events', json=e, headers=device).status_code == 422
    assert c.get(BASE, headers=operator).json()['events'] == []


def test_existing_device_cannot_be_replaced_without_key(setup):
    c, device, _ = setup
    assert c.post('/api/mobile/devices/register', json={'target_id':'sms-phone'}).status_code == 401
    assert c.post('/api/mobile/devices/register', json={'target_id':' sms-phone '}).status_code == 401
    assert c.post('/api/mobile/devices/register', json={'target_id':'sms-phone', 'previous_device_key':device['X-Device-Key']}).status_code == 200
    assert c.post(BASE+'/events', json=event(), headers=device).status_code == 401


def test_other_device_cannot_upload_and_disable_clears_inbox(setup):
    c, device, operator = setup
    other = c.post('/api/mobile/devices/register', json={'target_id':'sms-other'}).json()
    assert c.post(BASE+'/events', headers={'X-Device-Key':other['device_key']}, json=event()).status_code == 401
    c.post(BASE+'/events', headers=device, json=event())
    report = dict(enabled=False, permission=True, relay_enabled=True, default_sms=False,
                  android_version='16', app_version='0.6.0', pending=0)
    assert c.post(BASE+'/status', headers=device, json=report).status_code == 200
    assert not c.get(BASE, headers=operator).json()['events']
    assert c.get(BASE+'/status', headers=operator).json()['sms']['enabled'] is False


def test_long_wait_wakes_on_arrival_and_ttl():
    async def run():
        inbox = SmsInbox()
        cursor = inbox.cursor()
        waiting = asyncio.create_task(inbox.read('phone', cursor, 5, '', False))
        await asyncio.sleep(0.01)
        start = time.monotonic()
        await inbox.add('phone', SmsEvent(**event()))
        result = await waiting
        assert time.monotonic() - start < 0.5
        assert len(result['events']) == 1
        inbox.events[0]['expires_at'] = time.time()-1
        assert not (await inbox.read('phone', None, 0, '', False))['events']
    asyncio.run(run())


def test_numeric_candidate_boundaries():
    assert otp_candidates('验证码: 003456; 手机 13800138000') == ['003456']
    assert otp_candidates('订单编号 123456') == []
    assert otp_candidates('Your code is 1234 or 567890') == ['1234', '567890']


def test_validation_error_does_not_echo_sms_content(setup):
    c, device, _ = setup
    e = event(); e['body'] = 'PRIVATE-SMS-CONTENT' * 600
    response = c.post(BASE+'/events', json=e, headers=device)
    assert response.status_code == 422
    assert 'PRIVATE-SMS-CONTENT' not in response.text
