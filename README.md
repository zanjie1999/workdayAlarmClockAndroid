# 工作咩闹钟
<img width="240" height="240" src="https://github.com/user-attachments/assets/de4e9f0b-16ed-4e68-a8eb-b9f039b12f64" />


[workdayAlarmClockGo](https://github.com/zanjie1999/workdayAlarmClockGo)的Android服务端

工作日闹钟（法定节假日、调休、大小周、指定日期等规则）｜小智AI语音助手｜网易云音乐、QQ音乐、酷狗音乐与网络电台｜局域网音视频串流（电脑音箱 / 麦克风 / 显示器、全屋同步播放）｜WebDAV轻NAS文件管理｜高性能IP摄像头服务｜桌面时钟（用于触屏音箱大屏时钟、用于圆形方形大数字小屏时钟）|静态动态壁纸轮换｜通知转发

### 技术亮点
- 基于 Go 实现跨平台服务端，另还有Android和LVGL壳。
- 涉及音频输出适配，包括 ALSA、TinyALSA、GStreamer 等。
- 局域网音频串流实测端到端延迟最高约 100ms。
- 3 台性能差距悬殊，不同系统，不同CPU架构的设备连续播放 1.5 小时仍能保持同步。
- 部分硬件的特殊适配，如 Android 摄像头云台控制，音箱LED灯板等。

### 这个程序将解决传统闹钟的几个问题：
1. 在节假日调休的情况下，该响的时候不响不该响的时候响
2. 闹钟铃声千篇一律，天天一样，容易听腻
3. 闹钟时间不够长，声音不够大，容易睡过头
4. 小爱音响断网后闹钟不会响
5. 闹钟随机音乐不能放我喜欢的歌
6. 随机播放重复概率过高
7. 无法设置指定日期的闹钟
8. 无大小周支持

### 核心功能
- **灵活的工作日规则**：支持法定节假日、调休补班、大小周等复杂排班规则，自动计算闹钟时间。
- **个性化音乐闹钟**：支持网易云音乐、QQ音乐、酷狗等音乐播放方式，也能播放网络电台和本地文件，每天可以使用不同的闹钟铃声，让每天从不同的音乐开始。
- **AI 语音助手**：接入小智 AI（Linux、Android），支持语音唤醒、对话与打断。
- **跨平台运行**：使用 Go 重构服务端，支持 Linux、Android、Windows、macOS 等多种运行环境，其中 Linux 和 Android 适配最好。
- **WebDAV 文件管理**：支持通过 WebDAV 管理音乐等文件资源。
- **局域网音频串流**：将手机、电视盒子等设备变成电脑的网络音箱，支持多设备同步播放。
- **局域网视频串流**：支持局域网音视频传输及相关设备控制功能。
- **低资源运行**：针对骁龙 210 等低配置设备进行资源优化，Android 环境内存占用约 47MB。‘

#### 你可以到右侧release中下载安装包
授权root权限或是开启辅助功能权限都可以自动完成更新  

如果要编译，请将Go编译输出的linux arm的二进制文件和linux arm64的二进制文件重命名放到
```
项目目录/app/libs/armeabi-v7a/libWorkdayAlarmClock.so
项目目录/app/libs/arm64-v8a/libWorkdayAlarmClock.so
项目目录/app/libs/x86/libWorkdayAlarmClock.so
```
你可以把文件换成你自己的程序，使用本程序作为启动器  
需要打包release包二进制文件才会被打包进去，然后安装启动  
```
adb install -r .\app\release\app-release.apk ; adb shell am start -n com.zyyme.workdayalarmclock/.MainActivity
```

## 功能介绍
#### [麻烦先看Go端的功能介绍，相同功能不再复述](https://github.com/zanjie1999/workdayAlarmClockGo#%E5%8A%9F%E8%83%BD%E4%BB%8B%E7%BB%8D)  

v59重构了音乐播放器的部分，增加了均衡器，仅在app内生效，且支持Android4.1及以上系统  

#### 按键说明
你可以在“按键绑定”功能中自由的绑定按键

媒体按键：  
在不播放时，按下停止键将唤醒小智（如果启用了），按上一首和播放按钮按钮将播放默认歌单  
在播放或暂停时，如果没有上一首，按上一首将随机播放当前播放列表，如果有，则可以往回倒1首，只会保留1首的播放记录  
在任何时候双击播放键，将唤醒小智（如果启用了）  
多击键：  
长按停止，单击播放暂停，双击下一首，三击上一首，四击唤醒小智（如果启用了）  

按键机在所有界面上都可以长按确认键打开菜单


### 右上角菜单
23.0开始文件flag迁移到了app右上角的菜单里，几乎所有设置都在这里  
如果你启动后看到的是时钟，返回即可回到控制台  
也可以在控制台长按方向键确认键或回车键打开；设置打开后可用方向键移动、确认键或回车键选择  

<img width="428" height="262" src="https://github.com/user-attachments/assets/f613edf2-40b0-416a-b6ec-55cbedf06261" />

每个功能是做什么的应该还挺直观的，下面是一些注意事项  
1. “开机开热点”只适合比较新的系统，例如android9,需要开启辅助功能权限，是做给小魔镜用的
2. “授权熄屏权限”会引导你打开设备管理员权限，在闹钟开始时会自动亮屏，在闹钟结束时会自动锁屏  
3. 如果你还安装了投屏软件或是小爱同学app，打开“自动回到时钟”，会在别的app停止播放声音后10秒回到时钟界面，解决语音唤醒后界面不会自动消失的问题


### 作为电脑音箱
本来是Linux独享的功能，顺手写的，在做了个Windows上位机发现延迟跟没有一样，效果太好了，就给Android加上了，毕竟延迟比叮咚Play蓝牙低太多了  
在右上角菜单中打开“作为电脑音箱”即可，注意端口号是`8880`，跟工作咩闹钟Web服务不一样，跟IP摄像头功能的一样

Windows直接用上位机 [loopbackPost](https://github.com/zanjie1999/loopbackPost)  
macOS直接用上位机 [loopbackPost-mac](https://github.com/zanjie1999/loopbackPost-mac)  

或者用ffmpeg和curl（采集设备名按本机情况替换）：
```cmd
ffmpeg -f dshow -i audio="立体声混音 (Realtek High Definition Audio)" -acodec pcm_s16le -ar 44100 -ac 2 -f s16le - | curl.exe -T - "http://192.168.1.147:8880/aplay?rate=44100&channels=2"
```

### 作为电脑麦克风（WoMic麦克风）
兼容WoMic的电脑端，但可以提供更好的音质，并且能与小智AI语音唤醒共用麦克风  
在菜单中中打开“WoMic麦克风”即可开启，然后直接用电脑端端Wo Mic Client连接即可，连接后会有“嘟”的提示音  
不仅支持Wi-Fi连接，还支持USB连接模式和蓝牙连接模式，并且所有免费（官方增益功能收费），蓝牙模式比较苛刻，部分系统可能用不了，官方的也用不了哈哈哈  

### 作为电脑显示器
关于这个功能，如果你只是想串流当个副屏什么的，我推荐你去用群共享里的 咩Moonlight ，因为它我做了专门的优化，MTK延迟比官方低，支持到Android4，并且有自动连接和触摸输入等奇奇怪怪的功能  

这又是Linux独享的功能，实在手痒，顺手做了Android的，性能没有 咩Moonlight 优秀，画面会显示在 小屏时钟 的最上面，或者 大屏时钟 的壁纸位置，上面的组件会在10秒后自动隐藏，点击屏幕显示  
开启作为电脑音箱的同时会开启这个功能，临时征用一下音箱的屏幕显示个任务管理器或是挂机游戏什么的挺合适的，只需要电脑5%的CPU和2%的GPU，远低于Sunshine和Spacedesk  

Windows直接用上位机 [displayPost](https://github.com/zanjie1999/displayPost)  

默认的 `/fb` 是 MJPEG（每帧 JPEG 由手机 CPU 软解）。Android 5.0 及以上还可以把 H.264/H.265 裸流直接推到 `8880`，手机会交给系统解码器（一般就是硬解）并直接输出到屏幕，不需要先解成 Bitmap：

```cmd
:: H.264（使用dxgi采集第2个显示器也就是output_idx=1）
ffmpeg -f lavfi -i "ddagrab=output_idx=1:framerate=60:draw_mouse=1" -vf "hwdownload,format=bgra,format=yuv420p" -c:v libx264 -preset ultrafast -tune zerolatency -bf 0 -g 60 -profile:v high -x264-params aud=1 -f h264 - | curl.exe -T - "http://192.168.2.217:8880/fb264"
:: H.265（需要设备有 HEVC 解码器）
ffmpeg -f lavfi -i "ddagrab=output_idx=1:framerate=60:draw_mouse=1" -vf "hwdownload,format=bgra,format=yuv420p" -c:v libx265 -preset ultrafast -tune zerolatency -bf 0 -g 60 -profile:v mn -x265-params aud=1 -f hevc - | curl.exe -T - "http://192.168.2.217:8880/fb265"
:: h265 nvenc 1280 表现跟咩moonlight差不多了
ffmpeg -f lavfi -i "ddagrab=output_idx=0:framerate=60:draw_mouse=1" -vf "hwdownload,format=bgra,scale=1280:-2,format=yuv420p" -c:v hevc_nvenc -preset p1 -tune ull -zerolatency 1 -delay 0 -bf 0 -g 60 -profile:v mn -aud 1 -f hevc - | curl.exe -T - "http://192.168.1.152:8880/fb265"
:: 如果你要配开机启动，那就这样写，cmd是程序，后面是参数，在新窗口打开那就前面这样写start "名字" cmd...
cmd /c "ffmpeg -f lavfi -i "ddagrab=output_idx=0:framerate=30:draw_mouse=1" -vf "hwdownload,format=bgra,scale=1280:-2,format=yuv420p" -c:v hevc_nvenc -preset p1 -tune ull -zerolatency 1 -delay 0 -bf 0 -g 60 -profile:v main -aud 1 -f hevc - | curl.exe -T - "http://192.168.1.152:8880/fb265""
```
```bash
# 比如在mac上使用硬件编码，有延迟是正常的，因为avfoundation采集就是有延迟，分辨率越大越慢 我的显示器是设备4
ffmpeg -re -f avfoundation -framerate 30 -capture_cursor 1 -i "4:none" -vf "fps=30,scale=1280:-2" -c:v hevc_videotoolbox -b:v 4M -realtime 1 -bf 0 -g 60 -pix_fmt yuv420p -f hevc - | curl -T - "http://192.168.1.152:8880/fb265"
```

码流要是 Annex-B，每次连接从 SPS/PPS（H.265 还有 VPS）和 IDR 开始，GOP 建议 1～2 秒；`fb264`/`fb265` 与 `/fb` 互斥，同一个时间只能有一个画面串流。设备解不了或解码器初始化失败时会在手机上弹 Toast 并断开连接。  
至于上位机？Windows的硬件编码太复杂了，我不会写，所以没有hhhh  

### IP摄像头服务

<img width="700" alt="image" src="https://github.com/user-attachments/assets/e4d3c847-76ac-42b3-b210-e85bd7c3ef39" />

在右上角菜单中打开“IP摄像头”，第一次开启时可授权摄像头和麦克风权限。只授权其中一个也可以启动服务，未授权的设备不会输出对应的流。服务监听 `8880` 端口，摄像头编号从 `1` 开始  
可以在“摄像头密码”设置访问密码，留空则没有密码  
直接访问下面的地址可以打开播放页，并独立选择视频和声音，勾选MJPG时将强制使用MJPG模式，更高带宽占用，更大分辨率：  
```
http://设备IP:8880/
```
低延迟直播，秒杀市面上已有的软件，依然兼容到android4.0，突破兼容下限  
支持部分多摄像头的手机（有些是完全不暴露的是私有的这个没办法）  
**断开后摄像头会保活15秒，便于熄屏后OBS重连，所以断开后看到升降摄像头没有马上收回去，是正常的**  
可以直接将显示的蓝色地址复制，在OBS添加一个“媒体”，将画面放入OBS中

播放页中填写“摄像头密码”和编号，点击“播放”即可观看 H.264 视频。也可以直接访问 MJPEG 流：  
```
# 第一个摄像头，无密码
http://设备IP:8880/1

# 设置密码 abc 后
http://设备IP:8880/abc/1
```

Android 5.0 及以上还提供 H.264 fMP4 流，路径中加入 `avc` 即可，可以放到OBS中作为媒体输入  
```
http://设备IP:8880/avc/1
http://设备IP:8880/abc/avc/1
```

AVC 路由可通过查询参数 `b` 覆盖默认视频码率，单位为 kbps。例如 2000 表示 2 Mbps，也可与分辨率档位一起使用：
```
http://设备IP:8880/avc/1?b=2000
http://设备IP:8880/abc/avc/1/1?b=2000
```
不传 `b` 时按 `宽 × 高 × 3` bps 自动计算（约 0.1 bit/像素/帧，1080p 约 6 Mbps），限制在 128 kbps～20 Mbps；`b` 必须是正整数，最终码率会被限制在硬件编码器支持范围内

麦克风提供 AAC-LC fMP4 音频流，可以脱离摄像头单独播放。没有麦克风权限时该接口返回空内容：  
```
http://设备IP:8880/aac
http://设备IP:8880/abc/aac
# 开自动增益（响度均衡）
http://设备IP:8880/aac?ag=1
http://设备IP:8880/abc/aac?ag=1
```

另外还可以强制指定分辨率档位，默认会自动根据性能选择，数字越小越清晰
```
# 第一个摄像头第一档
http://设备IP:8880/1/1
# 有密码 abc
http://设备IP:8880/abc/1/1
```

### 小智AI
稍微折腾了下也是让小智AI在Android4.0跑起来了，强行兼容官方Api了属实是  
<img width="300" alt="image" src="https://github.com/user-attachments/assets/adbf3bfc-0bb3-4fe5-9d1b-e19c6d9a937d" />

双击确认键或者播放键（应用内）开始对话，大屏时钟模式单击中间空白处开始对话，小屏时钟模式在全屏后双击时间的区域开始对话，说话中再点一次可打断  
如果当前是停止播放，按停止键也可以唤醒  
如果开启了“连续对话”那只能等“静默结束超时”或者主动让他 退下/退出 来结束对话  
多击键按4下唤醒对话  

**一定要在小智控制台关闭“音乐”这一项官方服务** 不然播放歌曲时会出现混乱  
修改角色介绍，可以在最后追加你想播放的歌单  
```text

## 歌单ID
17373341336：只有神知道的世界

## 歌曲ID
1973314938：致爱

## wol开电脑mac地址
00:11:22:33:44:55：台式机

## 电台play地址
https://lhttp-hw.qtfm.cn/live/1260/64k.mp3：广东音乐之声
```

麦克风降噪效果很好，开了边放音乐都能边识别，但是音质很差，距离远效果差，因此默认是关的  
允许拍照后，就可以拍照识别物品了，默认后置，你还可以让他用前置拍  

说话打断 可以让你像打电话一样，直接在小智说话时说话打断他的话，建议开启 麦克风降噪 不然可能会自己打断自己

[语音唤醒需要安装语音唤醒插件（目前是40M）](https://github.com/zanjie1999/workdayAlarmClockAndroid/releases/tag/voicewake)  
是的你没有看错，语音唤醒插件是本体的4倍多，但是可以自定义唤醒词  
AI降噪也需要语音唤醒插件，他们都是本地运行的小AI模型  
<img width="300" alt="image" src="https://github.com/user-attachments/assets/ee2d2b9c-792e-43fa-a9b8-a422e964fe58" />

如果你使用的是随身Wi-Fi连蓝牙音响，你可以双击播放键来唤醒，要打开降噪开关才会使用蓝牙的麦克风，语音唤醒同理（用蓝牙音响的麦克风语音唤醒，音乐的音质会变差，这是蓝牙协议限制的）

自动增益 默认开启，如果语音识别效果不好，你可以用IP摄像头功能检查麦克风的声音  

如未给予辅助功能权限，则只能打开APP（APP名字可以不念全）、回到时钟  
在 辅助功能设置 中开启工作咩闹钟的辅助功能权限后，你可以唤醒小智，让他打开app，点击/滑动/长按屏幕上的内容，因为是纯文本交互，图片内容是看不到的，比如你可以说“打开微信”，“点击底部的发现”，“点击朋友圈”，这样的操作，或是“返回”，“多任务”，“回到主页”，“回到时钟”等操作，你还可以问他屏幕上有什么，就像Computer Use那样  


### 摄像头自动亮度(人脸识别、环境光传感器)
在右上角菜单打开“摄像头自动亮度”后，可以用前置摄像头估算环境亮度并调整屏幕为 0～4 档。IP摄像头正在使用摄像头时会优先使用 IP摄像头画面，自动亮度采样会暂停，非连续检测会在采样完成后释放摄像头  

如果设备有环境光传感器，则会显示环境光传感器的配置项，可以配置亮屏的亮度和熄屏的亮度  
如果环境光传感器非常不灵敏，比如只能检测到最多1lux，此时可以同时开启摄像头自动亮度，并设置较大的间隔，在环境光传感器在达到熄屏预知时还会用摄像头二次确认要不要关，这样既可以保证响应速度，也不用一直开着摄像头  

开启 人脸检测触发亮屏/无人脸熄屏 开关后，会检测摄像头画面中是否有人脸，有人看着就亮，否则10秒后会自动熄灭，在设置间隔>0后，每个间隔会检测摄像头没有拍到人脸（超时10秒）就会熄屏

开启IP摄像头服务后，获取当前亮度档位的接口为：
```
# 无密码
http://设备IP:8880/brightness

# 设置密码 abc 后
http://设备IP:8880/abc/brightness
```
接口返回纯文本数字 `0`～`4`，例如 `3`。

你还可以设置 定时亮屏 和 定时熄屏 来实现屏幕的定时开关，记得需要授予设备管理员权限才能熄屏  

### 小屏时钟模式 （智能手表）
点击控制台顶栏任意非右侧按钮的位置，或者点击常驻的通知，即可开启，或是作为双击电源键打开的相机来打开，勾选 时钟模式 可以默认启动到时钟模式  

<img width="430" height="206" src="https://github.com/user-attachments/assets/e5f55a3a-3f34-4804-bb00-512225d70d67" />

适合在小屏幕触摸屏设备上使用，比如说智能手表，大屏设备也可以用，有自适应  
圆形屏幕拥有环形的进度条  
<img width="400" alt="image" src="https://github.com/user-attachments/assets/5ad8cfaa-3ea5-47ed-a02c-1c3f384e6a9b" />

短按显示时间（如果开启了吧唧模式）
短按显示播放控件  
双击唤醒小智（如果开启了）  
长按熄屏（如果给了设备管理员权限）  
上划显示菜单，也可以长按方向键确认键或回车键打开，打开后可用方向键移动、确认键或回车键选择  
在左右边上下滑动可以调节亮度和音量  

<img width="400" alt="image" src="https://github.com/user-attachments/assets/a3f69300-36c5-4261-a315-b4e761aa439b" />

在小尺寸屏幕上控件会铺满屏幕：  
<img width="400" alt="image" src="https://github.com/user-attachments/assets/3ef627bc-c870-4f0e-bacc-b5c7dd8cff04" />

向下滚动可以看到播放列表：  
<img width="400" alt="image" src="https://github.com/user-attachments/assets/59abb41a-026b-4fdb-91f7-d0553a3da7cb" />

在稍大屏的幕上会居中显示：  
<img width="400" alt="image" src="https://github.com/user-attachments/assets/2049e500-0c19-45d7-81dc-37bf41902412" />

横屏时则是左右布局：  
<img width="1280" height="799" alt="image" src="https://github.com/user-attachments/assets/72f150dd-3977-4cc9-91e0-94321a1f9ef4" />


开启吧唧模式后会只显示图片，可以设置多张图片，在菜单中切换，每小时自动切换，支持图片和视频（同 大屏时钟模式）  

缩小时钟 可以缩小时间和日期，以展示壁纸为主，在圆形屏幕上不会显示日期，并且文字不会显示到屏幕之外   
<img width="400" alt="image" src="https://github.com/user-attachments/assets/8dbb7e0c-ed5b-45e3-b0dd-22aed7181ad3" />


### 灵动时钟（小屏时钟样式）
参考iOS27.3删掉的待机显示时钟制作，包括时间更新动画，从 [可泺KoCleo的 工作咩MaterialYou](https://github.com/KoCleo/workdayAlarmClockAndroid-MaterialYou) 移植来的，并做了一些修改，可以在小屏时钟的上划菜单中切换时钟样式  
<img width="1664" alt="image" src="https://github.com/user-attachments/assets/17504295-6d17-4f24-ba9d-18df6b56ecde" />  
歌词、天气报警等提示信息将以悬浮通知的方式显示  
另外主题色中还有低配版液态玻璃，配合壁纸效果还行  
<img width="1280" height="800" alt="image" src="https://github.com/user-attachments/assets/bcaaea90-dbbd-42ed-a640-cfdeba5c5b0d" />



### 大屏时钟模式
在右上角菜单中勾选 使用大屏时钟 即可开启，再点击顶部空白区域即可进入，勾选 时钟模式 可以默认启动到时钟模式  
<img width="1280" height="797" alt="image" src="https://github.com/user-attachments/assets/24742a4a-b9a0-46be-bd56-800ef2ce6ef8" />
长按中间的空白区域，可以进入设置，调节各个组件的位置和设置壁纸  
也可以长按方向键确认键或回车键打开设置；设置打开后可用方向键移动、确认键或回车键选择  
在左右边上下滑动可以调节亮度和音量  

点击歌曲名称的位置可以显示播放列表：  
<img width="500" alt="image" src="https://github.com/user-attachments/assets/23ceb8b7-4f16-4d08-aa3e-e30a038d3d8c" />

将图片放到内置存储的 `zyymeWallpaper` 中可每小时随机轮换  
界面为横屏设计，但是不限制屏幕方向，你看可以自行旋转屏幕  

41.0开始支持mp4格式的视频作为壁纸（具体什么编码看你设备的解码器支持什么，一般avc）

小提示，你可以把内容拼在 `http://192.168.1.152:8080/echo?msg=WEATHERAL%20` 后面，让内容显示在顶部歌词的位置，虽然这是为天气预警信息显示设计的，但你可以把任意信息推到上面显示

#### 待办事项 小组件
填写待办接口URL后，可以在大屏时钟模式使用待办事项组件  
支持两种接口返回格式：  
1. 纯文本
2. JsonArray
```
["待办1","待办2","待办3"]
```
点击组件可以刷新

#### 置顶应用 小组件
字面意思，可以展示应用列表里置顶的应用，长按可以打开应用列表

#### 我的歌单
可以使用内置浏览器打开Web控制台，实现点击即放的播放控制  
<img width="1280" height="800" alt="image" src="https://github.com/user-attachments/assets/40ef7d94-d976-49d2-bcc7-8df90c97ad1e" />

#### 倒计时
就像微波炉的按钮，时间按钮是累加的，比如你按1和0.5就是一分半  
<img width="300" src="https://github.com/user-attachments/assets/0478006a-3501-4252-a809-8625e91259b4" />  
还可以让AI设置“10分钟后提醒我关电源”这样的功能  
<img width="300" src="https://github.com/user-attachments/assets/d767494d-0ac0-4bf3-8b84-74d9bdb99e26" />  


### 应用列表
<img width="430" height="268" src="https://github.com/user-attachments/assets/48efb0ac-5c74-49f8-9de2-e72fe386a3ee" />

代替启动器（也就是桌面），实现启动器启动应用这一功能，支持纯按键操作  
控制台长按顶栏，点击时钟模式顶部（横屏没有这块），“应用”按钮，按HOME键，都可以打开  
长按应用图标在列表中置顶/取消置顶，长按名称部分进入应用信息

### 播放列表
这其实是为了按键机开发的功能  
<img width="400" alt="image" src="https://github.com/user-attachments/assets/4f2e3bab-e0a3-4fd2-ac13-a916f0bc8a62" />

左右可以翻页，上下可以移动光标，确认可以播放，这样哪怕是播放默认的歌单，在随机后也能看到待播放的音乐  
为了照护没有音量键的按键机，按键机上 * 键音量减，# 键音量加  


### 无屏设备模式
在右上角菜单勾选“无屏设备模式”后，电源键会按多击键处理：单击触发一键，双击下一首，三击上一首。同时勾选“作为桌面”时，Home键会回到控制台并触发一键。开机启动最终显示控制台，而不是时钟，节省性能


### 通知转发
填写通知转发URL后，收到的通知会以“标题：内容”的格式拼到url的最后进行发送  
这个功能可以将运行了工作咩闹钟的这台手机的通知和短信推送到指定的推送服务器  
如果是常驻通知，只会在出现时通知   
通知转发设置中可以开启“亮屏时不推送”，开启后仅在收到通知时屏幕未亮起的情况下转发  
也可以在应用黑名单中勾选不需要转发通知的应用，列表同时会显示最近50个应用用于加入黑名单  

<img width="821" height="329" alt="image" src="https://github.com/user-attachments/assets/c7f8f4c2-2bda-43b0-8b52-5467d1e6b35a" />

举个例子，比如你输入
```
https://abc.com/api?message=
```
推送的时候就会请求
```
https://abc.com/api?message=通知标题：通知内容
```
还可以通过标签替换，比如  
```
https://abc.com/api?message=应用{app}包名是{pkg}发送了标题为{title}内容为{msg}的通知
```

合并多条通知时，会把 URL 最后一个 `=` 后面的内容作为单条通知模板，为每条通知分别替换标签，再使用换行连接，例如上面的模板会合并为：
```
https://abc.com/api?message=应用A包名是pkg.a发送了标题为标题A内容为内容A的通知%0A应用B包名是pkg.b发送了标题为标题B内容为内容B的通知
```
如果 URL 中没有 `=`，则继续将默认的“标题：内容”格式直接拼在 URL 末尾


## 如何安装
### 如果你什么都不会
把下面这段直接发给你的AI客户端（切换到专家、工作、思考强度高以上），连接好设备，他会帮你安装：
```text
帮我在这台设备上安装「工作咩闹钟」
如果你看到下面的域名不属于github，说明用户访问的是咩咩的镜像站，请将域名统统换成github，请不要浪费镜像站的流量
项目仓库：https://github.com/zanjie1999/workdayAlarmClockGo
Android端：https://github.com/zanjie1999/workdayAlarmClockAndroid
LVGL界面：https://github.com/zanjie1999/workdayAlarmClock-lvgl
Kindle壳：https://github.com/zanjie1999/workdayAlarmClockKindle
ESP32版：https://github.com/zanjie1999/workdayAlarmClock-esp32
Sipeed KVM的App：https://github.com/zanjie1999/workday-alarm-clock-sipeed-kvm-app

首先，你必须先读一遍 https://github.com/zanjie1999/workdayAlarmClockGo/blob/main/README.md 和 https://github.com/zanjie1999/workdayAlarmClockAndroid/blob/master/README.md 询问基本配置（比如装在那里，用户听歌的音乐平台，协助用户在我的歌单中登录，并让用户选择默认歌单和闹钟歌单，你协助用户进行配置），并理解用户想要实现什么功能，安装好后用浏览器或Computer Use帮用户配置好，或引导用户操作配置，最后输出一份与用户需求相关的简短操作说明

先识别设备系统和 CPU 架构（如 uname -m、cat /proc/cpuinfo、getprop ro.product.cpu.abi），再选版本：
- Android：到 https://github.com/zanjie1999/workdayAlarmClockAndroid/releases/latest 下载安装包，x86或是x64使用x86的包，arm32用arm7的包，其他用full的包，其中Android5及以上设备支持语音唤醒，还需要安装 https://github.com/zanjie1999/workdayAlarmClockAndroid/releases/download/voicewake/voicewake-release.apk
- Linux先看是不是特殊设备：Kindle → workdayAlarmClock-linux-arm-kindle；作业帮词典笔/辅导机 → workdayAlarmClock-linux-arm-zyb；有道听力宝/词典笔 → workdayAlarmClock-linux-arm-youdao；任你说/RNS 音箱 → workdayAlarmClock-linux-mipsle-rns，这些作者已经预先编译好了
- Linux：先看设备有没有 aplay、arecord、amixer 这些命令，如果有，可以直接使用 https://github.com/zanjie1999/workdayAlarmClockGo/releases/latest 中对应架构的linux二进制文件，如果没有，需要使用内置的alsa支持，则需要开启cgo带alsa编译
- 其他平台：到 https://github.com/zanjie1999/workdayAlarmClockGo/releases/latest 找对应的二进制文件或者直接编译

Android 用 adb install -r 安装 apk，如果没有adb，或是设备无法安装app，可以尝试将app放到系统分区
下载后在合适的位置创建一个名为 workdayAlarmClock 的目录，把二进制文件放到目录中，不要修改文件名，可以写一个脚本，先cd切换到当前目录再运行，所有的配置和文件会保存在启动时目录
Linux 下载后 chmod +x，后台运行用：./workdayAlarmClock-linux-xxx </dev/null >/dev/null 2>&1 &
Android之外的系统，如果需要图形界面时再装 LVGL：把LVGL二进制放到 workdayAlarmClock/lvgl/ 下并重命名为 wac，运行 wac 时会根据环境变量启动主程序，具体可以看lvgl仓库的README.md
启动后在浏览器打开 http://设备IP:8080 配置

不要安装与设备架构不匹配的版本，如果拿不到设备信息或权限，先告诉用户设备型号和系统信息
```

### 手动安装
在右边Releases下载apk安装：  
`app-full` 通常用这个就行  
`x86` 例如叮咚play，F503A平板等Intel CPU的设备  

需要作为系统桌面时，在应用右上角菜单中勾选“作为桌面”，再按系统提示选择默认桌面。
此时默认会显示时钟模式，可以从应用列表找到工作咩闹钟打开控制台，  
除了长按菜单和应用按钮，还可以通过按home键打开应用列表，按返回键可以回到之前的App

### 部分系统比如MIUI或ColorOS需要长按图标到应用详情的电池设置中允许自启动，电池不优化，允许完全后台行为
然后打开 http://127.0.0.1:8080 进行配置，  
如果使用别的设备打开，需要将127.0.0.1换成设备的ip地址(可以在刚启动的日志看到或者安卓的wifi设置中看到)  
另外也可以作为一个终端使用，输入exit可以退出    
支持媒体按键，上一首的按钮在不播放时按一下可以播放默认的歌单，再按一下可以切换成随机播放，在播放时可以回到上一首（只有一首的记录）  
在暂停的时候按下一首可以停止（让没有停止按钮的设备可以停止）

点击顶栏空白的地方可以进入 [时钟模式](#时钟模式)，  
点击时间可以切换保持亮屏，点击日期可以切换浅色和深色主题

### 手动授权部分权限
如果在授权辅助功能时提示“受限制的设置”，请在系统设置，“应用”中找到工作咩闹钟，并在右上角菜单“允许受限制的设置”  
如果你的设置精简了设置，导致打不开设置项，可以用adb授权
```
# 辅助功能（开机启动，自动更新，AI操作屏幕）
adb shell settings put secure enabled_accessibility_services com.zyyme.workdayalarmclock/com.zyyme.workdayalarmclock.MeAccessibilityService
adb shell settings put secure accessibility_enabled 1
# 设备管理员（锁屏用的）
adb shell dpm set-active-admin com.zyyme.workdayalarmclock/.MeDeviceAdminReceiver
```


## 指令
```shell
# 退出
exit
# 启动
run
```
更多指令可以看[workdayAlarmClockGo 指令]([https://github.com/zanjie1999/workdayAlarmClockGo](https://github.com/zanjie1999/workdayAlarmClockGo#%E6%8C%87%E4%BB%A4))


## 特殊设备适配
### 一说宝宝1s
摸额头的触摸区域将瞬间显示当前电量强度，分为6格，越往右电量越高，18%左右的时候会显示一个（T T）的表情，要没电了会亮红灯，后续显示表情动画  
按下鼻子为停止播放，顶部播放控制按钮也可以使用

### 叮咚Play
为了解决Wi-Fi可能会自动断开的问题，需要运行一下
```
adb shell settings put global wifi_suspend_optimizations_enabled 0
```
修复麦克风请看 https://zyyme.com/fix-dingdong-play-mic.html  

请安装app-x86的apk，第一次安装如果没有adb，可以u盘启动Linux，放到系统分区的/system/app中  
关闭了一些硬件加速避免频繁更新布局导致Intel的GPU驱动崩溃  
勿扰模式的按键：  
短按播放/暂停  
双击下一首  
三击上一首  
3秒停止  
启动默认全屏时钟

### 多亲qf9 （按键机）  
使用上下左右键调节，确认键暂停，菜单键停止  
按下拨号键可以彻底退出程序  
可以点击通知来打开时钟模式，点应用图标打开控制台模式，此时通过方向键选择按钮按中间按键操作（可以达到触摸的效果）

### 黑皮诺科技的智能绘本机器人H22
就是绿色全志A33陪伴音箱
启动默认全屏时钟  
通过按键控制播放，需要先改按键，具体可以看BV1G9hdzkEz2  
适配了屏幕overscan

### 六个男孩智能科技的小魔镜
正面唯一的按钮：  
长按10秒启动小魔镜App，12秒启动咩Moonlight  
其他同多击键  
在设置中打开双击电源及打开相机，并双击电源选择 工作咩闹钟 始终打开，则可以双击电源键回到时钟模式  

### Bonjour闹钟
使用顶部触摸按钮按下去来控制（触摸容易误触，用不了一点），功能同多击键  
长按1秒音量+ 下一首
长按1秒音量- 上一首
开机启动需要将 工作咩闹钟 设置为启动器  

### 国美云音箱
注意这个机器看起来虽然是AOSP但是他内置PCDN！  
橙色按钮是一键按钮，实际为F11，功能同多击键

### BodyGuargz监控
人在传感器会输入F11，3秒一次，声音传感器会输入Camera键，30秒一次  
在控制台右上角菜单开启IP摄像头功能后，用浏览器访问设备的8880端口即可查看摄像头画面和控制云台  
可以通过 `/bgcam/status` 接口获取传感器状态  
<img width="500" alt="image" src="https://github.com/user-attachments/assets/13ec963d-b030-49d5-9f0a-723ac36bb65a" />

### Apme安培儿童智能机器人（白菜卖的会走路的机器人）
逆向了电机控制，于是成了带视频的遥控车？  
<img width="500" alt="image" src="https://github.com/user-attachments/assets/4a8af440-5a05-4562-ae04-7498172416c0" />

### 云米AI音箱
rk3128单核性能拉完了，但音质不错，被迫换了libopus  
做了灯控，一圈灯光会跟随音乐律动  
建议开启辅助功能，这样左上角的尖尖就可以点击返回，长按多任务了  

如果你的各种adb工具箱连不上，那你可以用adb命令行手动运行这个，就可以连上了    
```
adb root
adb shell
echo -n 'zyyme' > /sys/class/android_usb/android0/iSerial
exit
```

但是你会发现系统会将工作咩闹钟在切换App时杀掉，这时候需要
```
adb root
adb pull /system/etc/lowmem_package_filter.xml
```
把下载下来的文件改一下，在倒数第二行加入  
```
<prev package="com.zyyme.workdayalarmclock"/>
```
然后  
```
adb push lowmem_package_filter.xml /data/local/tmp/lowmem_package_filter.xml
cat /data/local/tmp/lowmem_package_filter.xml > /system/etc/lowmem_package_filter.xml
rm /data/local/tmp/lowmem_package_filter.xml
sync
reboot
```


### 如果设备无法投屏，又没有屏幕，如何修改Android中的设置
首先打开一个adb shell  
```
logcat | grep logView
```
这样可以看到控制台输出的日志  

然后打开我们的设置源码：[MeSettings.kt](https://github.com/zanjie1999/workdayAlarmClockAndroid/blob/master/app/src/main/java/com/zyyme/workdayalarmclock/MeSettings.kt)  
看到那一大堆KEY_开头的常量对应的值了吗，他们就是设置的key  
这时候你只需要访问web控制台的指定路径，即可进行设置  
举个例子，我的控制台访问地址是 `http://192.168.1.152:8080/` ，我想打开小智，  
也就是说我要将 `xiaozhi` 设置成 `true`（开），这时候只需要访问  
```
http://192.168.1.152:8080/echo?msg=MESETTING xiaozhi true
```
值"1", "true", "on", "yes"都可以代表开  
值"0", "false", "off", "no"都可以代表关  

其中按键绑定功能存储的是json字符串，你可以将下面这段删掉你不需绑定的按键的key，并修改键值（按下按键，可以在控制台输出中看到）
```
MESETTING key_bindings {"multi_click":126,"ai_wake":127,"stop":86,"play_pause":85,"volume_up":24,"volume_down":25,"previous":88,"next":87}
```

改完设置后重启一次确保设置生效，小智在访问 `/ai` 唤醒后可以在控制台看到激活码

### 协议 咩License
使用此项目视为您已阅读并同意遵守 [此LICENSE](https://github.com/zanjie1999/LICENSE)   
Using this project is deemed to indicate that you have read and agreed to abide by [this LICENSE](https://github.com/zanjie1999/LICENSE)   
