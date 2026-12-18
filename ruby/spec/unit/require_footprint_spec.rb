# frozen_string_literal: true

require "spec_helper"
require "open3"
require "rbconfig"

# `require "keycloak_sdk"` 가 무엇을 프로세스에 끌어오는가 — 새 프로세스에서 잰다(이 프로세스는 다른 spec 이 이미 무엇이든
# require 했다). B-01 전에는 rack-oauth2 가 ActiveSupport(core_ext 포함 — `Object#blank?` · `Hash#to_query` 를 전역으로
# 더한다)와 json-jwt · rack 을 함께 실었다. SDK 는 그 어느 것도 쓰지 않는다.
RSpec.describe KeycloakSdk do
  def loaded_after_require
    probe = 'require "keycloak_sdk"; print [defined?(ActiveSupport), defined?(Rack), defined?(JSON::JWT), ' \
            '"".respond_to?(:blank?)].inspect'
    out, err, status = Open3.capture3(RbConfig.ruby, "-I", File.expand_path("../../lib", __dir__), "-e", probe)
    raise "probe failed: #{err}" unless status.success?

    out
  end

  it "is required without loading ActiveSupport, rack-oauth2 or json-jwt" do
    expect(loaded_after_require).to eq("[nil, nil, nil, false]")
  end
end
