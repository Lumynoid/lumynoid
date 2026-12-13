from mod04 import clamp


def test_clamp():
    assert clamp(5, 0, 3) == 3 and clamp(-2, 0, 3) == 0 and clamp(2, 0, 3) == 2
