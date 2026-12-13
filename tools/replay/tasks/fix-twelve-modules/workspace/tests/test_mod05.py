from mod05 import celsius_to_f


def test_celsius_to_f():
    assert celsius_to_f(100) == 212 and celsius_to_f(0) == 32
