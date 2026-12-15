# Classifier training report

Training set: 146 prompts ({'easy': 54, 'medium': 47, 'hard': 45}), sha256 `f0ada9dd03f1`. 5-fold stratified cross-validation on the training set only; scores are after the linear calibration fitted on the same out-of-fold predictions (in-sample for the calibration, so slightly optimistic). The held-out check is eval/routing (see the classifier-only report).

| alpha | hard>easy | medium>easy | hard>medium | tier accuracy | hard→small | medium→small | easy→large |
| --- | --- | --- | --- | --- | --- | --- | --- |
| 1.0 | 0.984 | 0.873 | 0.916 | 0.77 | 0.04 | 0.30 | 0.00 |
| 3.0 | 0.988 | 0.892 | 0.930 | 0.77 | 0.04 | 0.30 | 0.00 |
| 10.0 | 0.994 | 0.910 | 0.940 | 0.78 | 0.02 | 0.26 | 0.00 |
| 30.0 (chosen) | 0.997 | 0.912 | 0.947 | 0.81 | 0.00 | 0.23 | 0.00 |
| 100.0 | 0.998 | 0.901 | 0.952 | 0.79 | 0.00 | 0.23 | 0.00 |
