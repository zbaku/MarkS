# guard 报告
- 包: com.marks.terminal   轮数: 1   耗时: 394s
- PASS=2 FAIL=11 SKIP=3

```
SCENARIO cold_start@r1 PASS 17s 5次 平均100ms 
SCENARIO kill_recover@r1 FAIL 场景内检查失败; 进程不存在; | 第1次被杀后无法重启 
SCENARIO kill_daemon@r1 SKIP 未设置 DAEMON
SCENARIO sessions@r1 FAIL 进程不存在; | 新建15个→标签栏滑动→逐个exit 
SCENARIO input@r1 FAIL 进程不存在; | 输入30行+长文本 
SCENARIO keys@r1 FAIL 进程不存在; | 14键×3+方向键连点 
SCENARIO flood@r1 FAIL 进程不存在; | yes/seq/urandom洪水各20s 
SCENARIO fullscreen@r1 FAIL 进程不存在; | vim/htop/less进出×8 
SCENARIO gestures@r1 FAIL 进程不存在; | 滚动/长按/点击×15 
SCENARIO lifecycle@r1 FAIL 进程不存在; | Home↔前台×20 
SCENARIO rotate@r1 FAIL 进程不存在; | 旋转×10 
SCENARIO ime@r1 FAIL 进程不存在; | 键盘弹收×10 
SCENARIO lock@r1 SKIP LOCK=1 才启用
SCENARIO selftest@r1 SKIP 未设置 DEBUG_ACTIONS
SCENARIO monkey@r1 FAIL 场景内检查失败; 进程不存在; | monkey未正常结束 
SCENARIO resources@r1 PASS 基线 pss=0KB threads=0 fds=0
```
