from mod06 import count_words


def test_count_words():
    assert count_words("a b  c") == 3 and count_words("") == 0
