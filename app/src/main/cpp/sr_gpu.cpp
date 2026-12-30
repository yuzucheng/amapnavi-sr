// This library is loaded only in the private :sr_gpu process.
#include <MNN/Interpreter.hpp>
#include <android/asset_manager_jni.h>
#include <jni.h>
#include <cmath>
#include <cstring>
#include <memory>
#include <string>
#include <mutex>

namespace {
using namespace MNN;
constexpr int pixels = 3*416*416;
struct Spec { const char *file; int first, second; };
constexpr Spec specs[] = {
    {"vision/lane.mnn",42*3549,32*104*104},
    {"vision/vehicle.mnn",48*6,48},
    {"vision/lstr.mnn",14,56},
    {"vision/cone.mnn",16*6,16}
};
struct Model {
    std::unique_ptr<Interpreter, decltype(&Interpreter::destroy)> net{nullptr, Interpreter::destroy};
    Session *session = nullptr;
    Tensor *input = nullptr, *out[2]{};
    std::unique_ptr<Tensor> host, result[2];
    bool init(AAssetManager *mgr, Spec spec, const std::string &cache) {
        std::unique_ptr<AAsset, decltype(&AAsset_close)> asset(
            AAssetManager_open(mgr,spec.file,AASSET_MODE_BUFFER), AAsset_close);
        if (!asset || !AAsset_getBuffer(asset.get())) return false;
        net.reset(Interpreter::createFromBuffer(AAsset_getBuffer(asset.get()), AAsset_getLength(asset.get())));
        if (!net) return false;
        net->setCacheFile((cache + "-fp16").c_str());
        ScheduleConfig config;
        config.type = MNN_FORWARD_OPENCL;
        config.mode = MNN_GPU_TUNING_FAST;
        BackendConfig backend;
        backend.precision = BackendConfig::Precision_Low;
        config.backendConfig = &backend;
        session = net->createSession(config);
        int backends[8] = {-1};
        if (!session || !net->getSessionInfo(session,Interpreter::BACKENDS,backends)
            || backends[0]!=MNN_FORWARD_OPENCL) return false;
        net->updateCacheFile(session);
        input = net->getSessionInput(session,"images");
        if (!input) return false;
        host.reset(new Tensor(input,Tensor::CAFFE));
        if (host->size()!=pixels*sizeof(float)) return false;
        for(int i=0;i<2;i++) {
            out[i]=net->getSessionOutput(session,i?"output1":"output0");
            if(!out[i]) return false;
            result[i].reset(new Tensor(out[i],Tensor::CAFFE));
            if(result[i]->size()!=(i?spec.second:spec.first)*sizeof(float)) return false;
        }
        return true;
    }
    bool run(float *buf) {
        memcpy(host->host<float>(),buf,pixels*sizeof(float));
        if(!input->copyFromHostTensor(host.get()) || net->runSession(session)!=NO_ERROR) return false;
        for(int i=0;i<2;i++) {
            if(!out[i]->copyToHostTensor(result[i].get())) return false;
            auto values=result[i]->host<float>();
            for(int k=0;k<result[i]->elementSize();k++) if(!std::isfinite(values[k])) return false;
            memcpy(buf,values,result[i]->size());
            buf+=result[i]->elementSize();
        }
        return true;
    }
};
std::unique_ptr<Model> models[4];
std::mutex locks[4];
}
extern "C" JNIEXPORT jboolean JNICALL
Java_com_carrot_amapnavi_SrGpuService_compute(JNIEnv* env,jobject,jobject assets,jint id,jobject memory,jstring path) {
    if(id<0 || id>=4 || env->GetDirectBufferCapacity(memory)<pixels*sizeof(float)) return false;
    auto data=static_cast<float*>(env->GetDirectBufferAddress(memory));
    if(!data)return false;
    std::lock_guard<std::mutex> guard(locks[id]);
    try {
        if(!models[id]) {
            auto m=std::make_unique<Model>();
            const char *name=env->GetStringUTFChars(path,nullptr);
            if(!name)return false;
            std::string cache(name);
            env->ReleaseStringUTFChars(path,name);
            if(!m->init(AAssetManager_fromJava(env,assets),specs[id],cache)) return false;
            models[id]=std::move(m);
        }
        if(models[id]->run(data))return true;
    } catch(...) {}
    models[id].reset();
    return false;
}
