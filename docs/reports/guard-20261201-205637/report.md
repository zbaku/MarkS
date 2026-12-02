# guard 报告
- 包: com.marks.terminal   轮数: 1   耗时: 373s
- PASS=15 FAIL=0 SKIP=1

```
SCENARIO cold_start@r1 PASS 12s 3次 平均783ms 
SCENARIO kill_recover@r1 PASS 23s 杀进程×3均可重启 
SCENARIO kill_daemon@r1 PASS 22s 杀守护进程×2均可恢复 
SCENARIO sessions@r1 PASS 29s 新建8个→滑动切换→exit→关闭收敛(剩余1) 
SCENARIO input@r1 PASS 5s 输入15行+长文本 
SCENARIO keys@r1 PASS 17s 14键×2+方向键连点 
SCENARIO flood@r1 PASS 30s yes/seq/urandom洪水各8s 
SCENARIO fullscreen@r1 PASS 34s vim/top/less进出×4 
SCENARIO gestures@r1 PASS 28s 滚动/长按/点击×8 
SCENARIO lifecycle@r1 PASS 31s Home↔前台×10 
SCENARIO rotate@r1 PASS 16s 旋转×5 
SCENARIO ime@r1 PASS 11s 键盘弹收×5(弹出命中5次) 
SCENARIO lock@r1 SKIP LOCK=1 才启用
SCENARIO selftest@r1 PASS 9s stage4_drill:PASS stage6_compat:PASS logs_drill:PASS 
SCENARIO monkey@r1 PASS 98s monkey 600事件 
SCENARIO resources@r1 PASS 基线 pss=135997KB threads=70 fds=239
```
