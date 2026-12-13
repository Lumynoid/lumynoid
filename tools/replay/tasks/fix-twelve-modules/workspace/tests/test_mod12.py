from mod12 import join_words


def test_join_words():
    assert join_words(["a", "b", "c"]) == "a b c"
