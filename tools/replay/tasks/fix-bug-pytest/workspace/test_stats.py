from stats import average, median, spread


def test_average():
    assert average([2, 4, 6]) == 4
    assert average([10]) == 10


def test_average_of_nothing():
    assert average([]) == 0.0


def test_median():
    assert median([5, 1, 3]) == 3
    assert median([1, 2, 3, 4]) == 2.5


def test_spread():
    assert spread([4, 9, 1]) == 8
