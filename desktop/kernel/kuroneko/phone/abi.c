// Compare the native helper's ioctl encodings against the vendor arm64 UAPI.
#include <stddef.h>
#include <linux/videodev2.h>
#include <linux/usb/video.h>
#include <sound/asound.h>
#ifdef LEGACY
#include "vendor_uvc.h"
#else
#include <linux/usb/g_uvc.h>
#endif
const unsigned long values[] = {
    UVC_EVENT_FIRST,UVC_EVENT_LAST,UVCIOC_SEND_RESPONSE,sizeof(struct uvc_event),
    sizeof(struct uvc_streaming_control),offsetof(struct uvc_streaming_control,dwMaxPayloadTransferSize),
    VIDIOC_QUERYCAP,VIDIOC_S_FMT,VIDIOC_REQBUFS,VIDIOC_QUERYBUF,
    VIDIOC_DQEVENT,VIDIOC_SUBSCRIBE_EVENT,VIDIOC_STREAMON,VIDIOC_STREAMOFF,
    VIDIOC_DQBUF,VIDIOC_QBUF,offsetof(struct v4l2_buffer,m),offsetof(struct v4l2_event,u),
    SNDRV_CTL_IOCTL_CARD_INFO,SNDRV_PCM_IOCTL_INFO,SNDRV_PCM_IOCTL_HW_PARAMS,
    SNDRV_PCM_IOCTL_STATUS,SNDRV_PCM_IOCTL_PREPARE,SNDRV_PCM_IOCTL_DROP,
    SNDRV_PCM_IOCTL_WRITEI_FRAMES,offsetof(struct snd_pcm_status,hw_ptr),
    offsetof(struct snd_pcm_status,avail),SNDRV_PCM_IOCTL_SW_PARAMS,sizeof(struct snd_pcm_sw_params),
    offsetof(struct snd_pcm_sw_params,period_step),offsetof(struct snd_pcm_sw_params,avail_min),
    offsetof(struct snd_pcm_sw_params,start_threshold),offsetof(struct snd_pcm_sw_params,stop_threshold),
    offsetof(struct snd_pcm_hw_params,intervals),SNDRV_PCM_FORMAT_S16_LE,
    SNDRV_PCM_HW_PARAM_RATE,SNDRV_PCM_HW_PARAM_PERIOD_SIZE,SNDRV_PCM_HW_PARAM_PERIODS
};
