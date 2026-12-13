#!/bin/bash
set -e
python3 gen_table.py > out/table.txt
sort -n out/table.txt > sorted.txt
wc -l sorted.txt
