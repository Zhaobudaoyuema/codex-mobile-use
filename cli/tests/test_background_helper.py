import pytest

from cli.start_background_helper import adb_command, parse_launch_info


SAMPLE = """Result: Bundle[{package=com.tianshangfei.mobileuse, uid=10123, apk=/data/app/~~abc/com.tianshangfei.mobileuse/base.apk, helper=com.tianshangfei.mobileuse.background.FlyHelperMain, cert=0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef, nonce=abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMN012345}]"""


def test_parse_launch_info_without_executing_bundle_text():
    info = parse_launch_info(SAMPLE)
    assert info["package"] == "com.tianshangfei.mobileuse"
    assert info["uid"] == "10123"
    assert info["apk"].endswith("base.apk")


def test_parse_launch_info_rejects_wrong_identity_or_missing_nonce():
    with pytest.raises(ValueError):
        parse_launch_info(SAMPLE.replace("com.tianshangfei.mobileuse.background.FlyHelperMain", "com.other.Main"))
    with pytest.raises(ValueError):
        parse_launch_info("Bundle[{package=com.tianshangfei.mobileuse}]")


def test_adb_serial_is_a_separate_argument():
    assert adb_command("adb", "device-1") == ["adb", "-s", "device-1"]
