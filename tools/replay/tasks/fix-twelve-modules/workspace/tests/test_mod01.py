from mod01 import add


def test_add():
    assert add(2, 3) == 5 and add(-1, 1) == 0
