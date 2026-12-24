#include <dlfcn.h>
#include <jni.h>

#include <algorithm>
#include <array>
#include <cmath>
#include <memory>
#include <stdexcept>
#include <vector>

#define ORT_API_MANUAL_INIT
#include <onnxruntime_cxx_api.h>

namespace {

const Ort::Env& Runtime() {
  static const Ort::Env env = [] {
    // Use the runtime already packaged by the sherpa-onnx module.
    void* library = dlopen("libonnxruntime.so", RTLD_NOW | RTLD_LOCAL);
    if (!library) throw std::runtime_error("Unable to load ONNX Runtime");
    auto get_api_base = reinterpret_cast<decltype(&OrtGetApiBase)>(dlsym(library, "OrtGetApiBase"));
    const OrtApi* api = get_api_base ? get_api_base()->GetApi(ORT_API_VERSION) : nullptr;
    if (!api) {
      dlclose(library);
      throw std::runtime_error("ONNX Runtime does not provide the required API");
    }
    Ort::InitApi(api);
    return Ort::Env(ORT_LOGGING_LEVEL_WARNING, "CaptionCorrection");
  }();
  return env;
}

void ThrowJavaException(JNIEnv* env, const std::exception& error) {
  if (!env->ExceptionCheck()) {
    env->ThrowNew(env->FindClass("java/lang/IllegalStateException"), error.what());
  }
}

double LogProbability(const float* logits, size_t size, size_t token) {
  if (token >= size) throw std::runtime_error("Token outside the RBT3 vocabulary");
  const double maximum = *std::max_element(logits, logits + size);
  double sum = 0;
  for (size_t i = 0; i < size; ++i) {
    sum += std::exp(logits[i] - maximum);
  }
  return logits[token] - maximum - std::log(sum);
}

}  // namespace

extern "C" JNIEXPORT jlong JNICALL
Java_com_photophonograph_rbt3_Rbt3Model_openSession(JNIEnv* env, jobject, jstring path) {
  const char* chars = env->GetStringUTFChars(path, nullptr);
  if (!chars) return 0;
  auto release_path = [env, path](const char* value) { env->ReleaseStringUTFChars(path, value); };
  const std::unique_ptr<const char, decltype(release_path)> model_path(chars, release_path);
  try {
    const auto& runtime = Runtime();
    Ort::SessionOptions options;
    options.SetIntraOpNumThreads(2);
    return reinterpret_cast<jlong>(new Ort::Session(runtime, model_path.get(), options));
  } catch (const std::exception& error) {
    ThrowJavaException(env, error);
    return 0;
  }
}

extern "C" JNIEXPORT jdouble JNICALL
Java_com_photophonograph_rbt3_Rbt3Model_compareMaskedPosition(
    JNIEnv* env, jobject, jlong handle, jintArray preferred, jintArray alternative,
    jint position, jint mask) {
  try {
    auto& session = *reinterpret_cast<Ort::Session*>(handle);
    const auto length = env->GetArrayLength(preferred);
    if (length != env->GetArrayLength(alternative) || position <= 0 || position >= length - 1) {
      throw std::invalid_argument("Invalid RBT3 inputs");
    }

    std::vector<jint> tokens(2 * length);
    env->GetIntArrayRegion(preferred, 0, length, tokens.data());
    env->GetIntArrayRegion(alternative, 0, length, tokens.data() + length);
    if (env->ExceptionCheck()) return 0;

    const auto preferred_token = tokens[position];
    const auto alternative_token = tokens[length + position];
    tokens[position] = mask;
    tokens[length + position] = mask;
    std::vector<int64_t> input_ids(tokens.begin(), tokens.end());
    std::vector<int64_t> attention(input_ids.size(), 1);
    std::vector<int64_t> segments(input_ids.size(), 0);
    const std::array<int64_t, 2> shape{2, length};
    const auto cpu = Ort::MemoryInfo::CreateCpu(OrtArenaAllocator, OrtMemTypeDefault);
    std::array<Ort::Value, 3> inputs{
        Ort::Value::CreateTensor<int64_t>(cpu, input_ids.data(), input_ids.size(), shape.data(), shape.size()),
        Ort::Value::CreateTensor<int64_t>(cpu, attention.data(), attention.size(), shape.data(), shape.size()),
        Ort::Value::CreateTensor<int64_t>(cpu, segments.data(), segments.size(), shape.data(), shape.size()),
    };
    constexpr std::array<const char*, 3> input_names{"input_ids", "attention_mask", "token_type_ids"};
    constexpr std::array<const char*, 1> output_names{"logits"};
    const auto output = session.Run(Ort::RunOptions{nullptr}, input_names.data(), inputs.data(), inputs.size(),
                                    output_names.data(), output_names.size());
    const auto output_shape = output.front().GetTensorTypeAndShapeInfo().GetShape();
    if (output_shape.size() != 3 || output_shape[0] != 2 || output_shape[1] != length || output_shape[2] <= 0) {
      throw std::runtime_error("Unexpected RBT3 output shape");
    }
    const auto vocab_size = static_cast<size_t>(output_shape[2]);
    const auto* logits = output.front().GetTensorData<float>();
    return LogProbability(logits + position * vocab_size, vocab_size, preferred_token) -
           LogProbability(logits + (length + position) * vocab_size, vocab_size, alternative_token);
  } catch (const std::exception& error) {
    ThrowJavaException(env, error);
    return 0;
  }
}

extern "C" JNIEXPORT void JNICALL
Java_com_photophonograph_rbt3_Rbt3Model_closeSession(JNIEnv*, jobject, jlong handle) {
  delete reinterpret_cast<Ort::Session*>(handle);
}
